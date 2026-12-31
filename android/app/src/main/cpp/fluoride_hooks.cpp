/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

#include <android/log.h>
#include <array>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <string>
#include <fstream>
#include <sstream>
#include <cctype>
#include <vector>
#include <fcntl.h>
#include <unistd.h>
#include <sys/stat.h>
#include <elf.h>
#include <atomic>
#include <jni.h>
#include "helpers.h"

#include "fluoride_hooks.h"

static std::atomic<bool> enableSdpHook(false);

static HookFunType hook_func = nullptr;

/*
 * Stufe 2: zwei Owner-LTK-Slots fuer das Find-My-Case.
 *
 * Android ist hier Central. Ohne bekannten PENC-Key stoesst `authReq = 1` nur ein
 * SMP-Pairing an, das FMNA-Accessories ablehnen; erst mit einem Key sendet der Stack
 * `HCI_LE_Enable_Encryption` (0x2019).
 *
 * Kill-Switch: injiziert wird nur, wenn `/data/misc/bluetooth/librepods_stage2` existiert.
 * Ohne die Datei sind alle Hooks reine Logging-Passthroughs.
 */

struct RawAddress {
    uint8_t address[6];
};

struct __attribute__((packed)) BtLePencKeys {
    uint8_t ltk[16];
    uint8_t rand[8];
    uint16_t ediv;
    uint8_t sec_level;
    uint8_t key_size;
};

static constexpr uint8_t kOwnerLtk[16] = {
        0x21, 0x33, 0x26, 0x41, 0x82, 0xd7, 0xd6, 0x80,
        0x39, 0xe4, 0xbf, 0x4d, 0xa9, 0x88, 0xbe, 0x1a};

static constexpr const char *kStage2Flag = "/data/misc/bluetooth/librepods_stage2";
static constexpr const char *kReverseLtkFlag = "/data/misc/bluetooth/librepods_rev_ltk";
static constexpr const char *kForcePublicOnRandomFlag =
        "/data/misc/bluetooth/librepods_force_public_on_random";
static constexpr const char *kOwnerConfigPath = "/data/misc/bluetooth/librepods_owner.conf";
static constexpr const char *kHookLogPath = "/data/misc/bluetooth/librepods_hook.log";

// btm_ble_set_encryption(RawAddress const&, tBTM_BLE_SEC_ACT, unsigned char)
// Die Registerbreite ist bewusst uint32_t: das Enum kann uint8_t oder int sein.
using FnBleSetEncryption = uint32_t (*)(const RawAddress &, uint32_t, uint32_t);
// btm_ble_start_encrypt(RawAddress const&, bool, std::__1::array<unsigned char, 16ul>*)
using FnBleStartEncrypt = uint32_t (*)(const RawAddress &, bool, std::array<uint8_t, 16> *);
// btm_ble_link_encrypted(RawAddress const&, unsigned char)
using FnBleLinkEncrypted = void (*)(const RawAddress &, uint32_t);

static FnBleSetEncryption original_btm_ble_set_encryption = nullptr;
static FnBleStartEncrypt original_btm_ble_start_encrypt = nullptr;
static FnBleLinkEncrypted original_btm_ble_link_encrypted = nullptr;

static void logToFile(const char *fmt, ...) {
    char msg[256];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(msg, sizeof(msg), fmt, ap);
    va_end(ap);

    LOGI("%s", msg);

    int fd = open(kHookLogPath, O_WRONLY | O_APPEND | O_CREAT, 0600);
    if (fd < 0) return;
    char line[320];
    int n = snprintf(line, sizeof(line), "%s\n", msg);
    if (n > 0) write(fd, line, static_cast<size_t>(n));
    close(fd);
}

static bool fileExists(const char *path) {
    return access(path, F_OK) == 0;
}

struct OwnerSlot {
    bool configured = false;
    uint8_t address[6]{};
    uint8_t ltk[16]{};
    bool reverse = false;
    const char *name = "";
};

struct OwnerConfig {
    bool enabled = false;
    OwnerSlot publicSlot{false, {}, {}, false, "public"};
    OwnerSlot randomSlot{false, {}, {}, false, "random"};
};

static std::string trim(std::string value) {
    while (!value.empty() && std::isspace(static_cast<unsigned char>(value.front()))) value.erase(value.begin());
    while (!value.empty() && std::isspace(static_cast<unsigned char>(value.back()))) value.pop_back();
    return value;
}

static bool parseHex(const std::string &text, uint8_t *out, size_t count) {
    if (text.size() != count * 2) return false;
    for (size_t i = 0; i < count; ++i) {
        auto hex = [](char c) -> int {
            if (c >= '0' && c <= '9') return c - '0';
            if (c >= 'a' && c <= 'f') return c - 'a' + 10;
            if (c >= 'A' && c <= 'F') return c - 'A' + 10;
            return -1;
        };
        int hi = hex(text[i * 2]);
        int lo = hex(text[i * 2 + 1]);
        if (hi < 0 || lo < 0) return false;
        out[i] = static_cast<uint8_t>((hi << 4) | lo);
    }
    return true;
}

static bool parseMac(const std::string &value, uint8_t out[6]) {
    std::string compact;
    for (char c : value) {
        if (c == ':' || c == '-') continue;
        compact.push_back(c);
    }
    return parseHex(compact, out, 6);
}

static bool parseBool(const std::string &value, bool *out) {
    if (value == "0") { *out = false; return true; }
    if (value == "1") { *out = true; return true; }
    return false;
}

static bool readOwnerConfig(OwnerConfig *config) {
    std::ifstream input(kOwnerConfigPath);
    if (!input) return false;

    std::string line;
    bool publicMac = false;
    bool randomMac = false;
    bool publicLtk = false;
    bool randomLtk = false;
    while (std::getline(input, line)) {
        line = trim(line);
        size_t separator = line.find('=');
        if (separator == std::string::npos) continue;
        std::string key = trim(line.substr(0, separator));
        std::string value = trim(line.substr(separator + 1));
        if (key == "enabled") config->enabled = value == "1";
        else if (key == "public_mac") publicMac = parseMac(value, config->publicSlot.address);
        else if (key == "random_mac") randomMac = parseMac(value, config->randomSlot.address);
        else if (key == "public_ltk") publicLtk = parseHex(value, config->publicSlot.ltk, 16);
        else if (key == "random_ltk") randomLtk = parseHex(value, config->randomSlot.ltk, 16);
        else if (key == "public_rev_ltk") config->publicSlot.reverse = value == "1";
        else if (key == "random_rev_ltk") config->randomSlot.reverse = value == "1";
    }

    // A rooted owner session may only have the rotating Case slot persisted. Do not
    // reject that configuration just because the optional public slot is absent.
    if (!config->enabled || (!publicMac && !(randomMac && randomLtk))) return false;
    if (publicMac) {
        if (!publicLtk) std::memcpy(config->publicSlot.ltk, kOwnerLtk, sizeof(kOwnerLtk));
        config->publicSlot.configured = true;
    }
    config->randomSlot.configured = randomMac && randomLtk;
    return true;
}

static bool addressMatches(const RawAddress &actual, const uint8_t expected[6]) {
    if (std::memcmp(actual.address, expected, 6) == 0) return true;
    for (size_t i = 0; i < 6; ++i) {
        if (actual.address[i] != expected[5 - i]) return false;
    }
    return true;
}

static const OwnerSlot *matchingSlot(const RawAddress &address, const OwnerConfig &config) {
    if (config.publicSlot.configured && addressMatches(address, config.publicSlot.address)) {
        return &config.publicSlot;
    }
    if (config.randomSlot.configured && addressMatches(address, config.randomSlot.address)) {
        return &config.randomSlot;
    }
    // The random address can rotate between the scan and the connection. In that case
    // the app must refresh random_mac before retrying; never fall back to another slot.
    return nullptr;
}

static uint32_t hookBtmBleSetEncryption(const RawAddress &bd_addr, uint32_t sec_act,
                                        uint32_t link_role) {
    if (!original_btm_ble_set_encryption) return 0;
    logToFile("btm_ble_set_encryption observed sec_act=%u role=%u", sec_act, link_role);

    OwnerConfig config;
    const OwnerSlot *slot = readOwnerConfig(&config) ? matchingSlot(bd_addr, config) : nullptr;
    if (slot) {
        bool inject = fileExists(kStage2Flag);
        bool reverse = slot->reverse || fileExists(kReverseLtkFlag);
        bool forcePublicOnRandom =
                slot == &config.randomSlot && fileExists(kForcePublicOnRandomFlag);
        logToFile("btm_ble_set_encryption slot=%s sec_act=%u role=%u inject=%d rev=%d force_public=%d",
                  slot->name, sec_act, link_role, inject ? 1 : 0, reverse ? 1 : 0,
                  forcePublicOnRandom ? 1 : 0);
        if (inject && original_btm_ble_start_encrypt) {
            std::array<uint8_t, 16> ltk{};
            for (int i = 0; i < 16; ++i) {
                const uint8_t *source = forcePublicOnRandom ? kOwnerLtk : slot->ltk;
                ltk[i] = reverse ? source[15 - i] : source[i];
            }
            uint32_t ltkHash = 2166136261u;
            for (uint8_t byte : ltk) {
                ltkHash ^= byte;
                ltkHash *= 16777619u;
            }
            logToFile("btm_ble_set_encryption preparing slot=%s ltk_hash=%08x",
                      slot->name, ltkHash);
            // Do not invoke the normal path first: it may create a competing
            // security transaction and overwrite the owner parameters.
            uint32_t status = original_btm_ble_start_encrypt(bd_addr, true, &ltk);
            logToFile("btm_ble_set_encryption owner_start status=%u", status);
            return status;
        }
    }

    return original_btm_ble_set_encryption(bd_addr, sec_act, link_role);
}

static uint32_t hookBtmBleStartEncrypt(const RawAddress &bda, bool use_stk,
                                       std::array<uint8_t, 16> *p_stk) {
    if (!original_btm_ble_start_encrypt) return 0;
    OwnerConfig config;
    const OwnerSlot *slot = readOwnerConfig(&config) ? matchingSlot(bda, config) : nullptr;
    bool inject = slot && fileExists(kStage2Flag);
    if (inject) {
        bool reverse = slot->reverse || fileExists(kReverseLtkFlag);
        std::array<uint8_t, 16> ltk{};
        for (int i = 0; i < 16; ++i) {
            ltk[i] = reverse ? slot->ltk[15 - i] : slot->ltk[i];
        }
        uint32_t ltkHash = 2166136261u;
        for (uint8_t byte : ltk) {
            ltkHash ^= byte;
            ltkHash *= 16777619u;
        }
        logToFile("btm_ble_start_encrypt slot=%s use_stk=%d ltk_hash=%08x",
                  slot->name, use_stk ? 1 : 0, ltkHash);
        return original_btm_ble_start_encrypt(bda, true, &ltk);
    }

    logToFile("btm_ble_start_encrypt observed use_stk=%d", use_stk ? 1 : 0);
    uint32_t status = original_btm_ble_start_encrypt(bda, use_stk, p_stk);
    if (slot) {
        logToFile("btm_ble_start_encrypt: use_stk=%d status=%u", use_stk ? 1 : 0, status);
    }
    return status;
}

static void hookBtmBleLinkEncrypted(const RawAddress &bda, uint32_t encr_enable) {
    OwnerConfig config;
    const OwnerSlot *slot = readOwnerConfig(&config) ? matchingSlot(bda, config) : nullptr;
    if (slot) {
        logToFile("btm_ble_link_encrypted: encr_enable=%u", encr_enable);
    }
    if (original_btm_ble_link_encrypted) {
        original_btm_ble_link_encrypted(bda, encr_enable);
    }
}

static uint8_t (*original_l2c_fcr_chk_chan_modes)(void *) = nullptr;

using FnL2caRegister = uint16_t (*)(uint16_t, const void *, bool, void *,
                                    uint16_t, uint16_t, uint16_t);
using FnL2cuFindRcbByPsm = void *(*)(uint16_t);

static FnL2caRegister original_L2CA_Register = nullptr;
static FnL2cuFindRcbByPsm original_l2cu_find_rcb_by_psm = nullptr;

static uint16_t hook_L2CA_Register(uint16_t psm, const void *p_cb_info,
                                   bool enable_snoop, void *p_ertm_info,
                                   uint16_t my_mtu, uint16_t required_remote_mtu,
                                   uint16_t sec_level) {
    if (!original_L2CA_Register) return 0;

    // Fluoride only allocates a Virtual PSM for client sockets when psm > 0x1000.
    // For BT_PSM_ATT (0x001F = 31), gatt_init_br() already owns the server RCB on 0x001F,
    // so an outgoing client L2CAP socket (pL2CA_ConnectInd_Cb == nullptr) overwrites and
    // later deregisters GATT's RCB, causing "unknown PSM: 31" and ACL drops.
    // Route client-only 0x001F registrations through sentinel 0x101F to get an isolated
    // Virtual PSM, then patch rcb->real_psm (+4) back to 0x001F (only if sentinel matches).
    if (psm == 0x001F && p_cb_info != nullptr && original_l2cu_find_rcb_by_psm != nullptr) {
        void *connectIndCb = *reinterpret_cast<void *const *>(p_cb_info);
        if (connectIndCb == nullptr) {
            uint16_t vpsm = original_L2CA_Register(
                    0x101F, p_cb_info, enable_snoop, p_ertm_info,
                    my_mtu, required_remote_mtu, sec_level);
            if (vpsm != 0) {
                auto *rcb = static_cast<uint8_t *>(original_l2cu_find_rcb_by_psm(vpsm));
                if (rcb != nullptr) {
                    auto *realPsmField = reinterpret_cast<uint16_t *>(rcb + 4);
                    if (*realPsmField == 0x101F) {
                        *realPsmField = 0x001F;
                        logToFile("L2CA_Register(PSM 31 client): vpsm=0x%04x real_psm 0x101F -> 0x001F",
                                  vpsm);
                    } else {
                        logToFile("L2CA_Register(PSM 31 client): unexpected real_psm=0x%04x at +4 (vpsm=0x%04x)",
                                  *realPsmField, vpsm);
                    }
                }
            }
            return vpsm;
        }
    }

    return original_L2CA_Register(psm, p_cb_info, enable_snoop, p_ertm_info,
                                  my_mtu, required_remote_mtu, sec_level);
}

uint8_t fake_l2c_fcr_chk_chan_modes(void *p_ccb) {
    LOGI("fake_l2c_fcr_chk_chan_modes called");
    uint8_t orig = 0;
    if (original_l2c_fcr_chk_chan_modes)
        orig = original_l2c_fcr_chk_chan_modes(p_ccb);

    LOGI("fake_l2c_fcr_chk_chan_modes: orig = %d, returning 1", orig);
    return 1;
}

static tBTA_STATUS (*original_BTA_DmSetLocalDiRecord)(tSDP_DI_RECORD *, uint32_t *) = nullptr;

/*
 * SDP_AddAttribute – im dynsym von libbluetooth_jni.so vorhanden (anders als
 * BTA_DmSetLocalDiRecord, das nur über .gnu_debugdata auflösbar ist).
 * Signatur unverändert seit Android 4.x (system/stack/sdp/sdp_api.cc).
 */
typedef bool (*SdpAddAttributeType)(uint32_t handle, uint16_t attr_id, uint8_t type,
                                    uint32_t len, uint8_t *p_val);

static SdpAddAttributeType original_SDP_AddAttribute = nullptr;

/* SDP-Datenelement-Typ "unsigned integer" (sdpdefs.h: UINT_DESC_TYPE). */
static constexpr uint8_t SDP_UINT_DESC_TYPE = 0;

/*
 * Apple-spezifische Attribute im PnP-Device-ID-Record (Service-UUID 0x1200).
 *
 * Die AirPods fragen bei jeder Classic-Verbindung genau diese Liste an
 * (Capture: PDU 0x06, t = 127,441 s):
 *   0x0201 VendorID · 0x0202 ProductID · 0x0203 Version · 0x0205 VendorIDSource
 *   0xA000 · 0xA001 · 0xAFFF
 *
 * Die ersten vier deckt der Vendor-ID-Hook ab. Für die drei Apple-spezifischen
 * Attribute existiert im tSDP_DI_RECORD kein Feld — sie müssen nachträglich in
 * denselben Record geschrieben werden.
 *
 * Werte aus dem iPhone-Capture (t = 127,441 s, Antwort-PDU 0x07):
 *   0xA000 = 0x00A026C4      (uint32)
 *   0xA001 = 0x00000000084D8C0D (uint64)
 *   0xAFFF = 0x0001          (uint16)
 *
 * ACHTUNG: Das sind gerätespezifische Werte des iPhone, keine Konstanten.
 * Sie werden hier verbatim übernommen, um die Attributliste zu vervollständigen.
 */
static void addAppleDidAttributes(uint32_t handle) {
    if (!original_SDP_AddAttribute) {
        LOGI("SDP_AddAttribute nicht aufgeloest – Apple-DID-Attribute uebersprungen");
        return;
    }

    uint8_t a000[4] = {0x00, 0xA0, 0x26, 0xC4};
    uint8_t a001[8] = {0x00, 0x00, 0x00, 0x00, 0x08, 0x4D, 0x8C, 0x0D};
    uint8_t afff[2] = {0x00, 0x01};

    bool ok0 = original_SDP_AddAttribute(handle, 0xA000, SDP_UINT_DESC_TYPE, sizeof(a000), a000);
    bool ok1 = original_SDP_AddAttribute(handle, 0xA001, SDP_UINT_DESC_TYPE, sizeof(a001), a001);
    bool ok2 = original_SDP_AddAttribute(handle, 0xAFFF, SDP_UINT_DESC_TYPE, sizeof(afff), afff);

    LOGI("Apple-DID-Attribute: 0xA000=%d 0xA001=%d 0xAFFF=%d (handle 0x%08x)",
         ok0, ok1, ok2, handle);
}

tBTA_STATUS fake_BTA_DmSetLocalDiRecord(tSDP_DI_RECORD *p_device_info, uint32_t *p_handle) {

    LOGI("fake_BTA_DmSetLocalDiRecord called");

    if (!original_BTA_DmSetLocalDiRecord)
        return BTA_FAILURE;

    const bool hookEnabled = enableSdpHook.load(std::memory_order_relaxed);

    if (hookEnabled && p_device_info) {
        /*
         * WICHTIG: vor dem Aufruf setzen, nicht danach. Die frühere Fassung rief das
         * Original zuerst mit dem unveränderten Record auf und danach noch zweimal –
         * der Stack registrierte also zuerst einen Record mit echtem Vendor. Das
         * könnte erklären, warum der Spoof nicht immer greift.
         */
        p_device_info->vendor = 0x004C;
        p_device_info->vendor_id_source = 0x0001;
        LOGI("vendor -> 0x004C (Apple), vendor_id_source -> 0x0001");
    }

    /* Genau ein Aufruf des Originals. */
    const tBTA_STATUS status = original_BTA_DmSetLocalDiRecord(p_device_info, p_handle);

    LOGI("fake_BTA_DmSetLocalDiRecord: status %d, handle %s", status,
         (p_handle ? "vorhanden" : "null"));

    if (hookEnabled && status == BTA_SUCCESS && p_handle && *p_handle != 0) {
        addAppleDidAttributes(*p_handle);
    }

    return status;
}


static bool hookLibrary(const char *libname) {
    LOGI("hookLibrary called with libname: %s", libname);

    if (!hook_func) {
        LOGE("hook_func not initialized");
        return false;
    }

    std::string path;
    if (!getLibraryPath(libname, path)) {
        LOGE("Failed to locate %s", libname);
        return false;
    }
    LOGI("hookLibrary: located path: %s", path.c_str());

    int fd = open(path.c_str(), O_RDONLY);
    if (fd < 0) {
        LOGE("hookLibrary: open failed");
        return false;
    }

    struct stat st{};
    if (fstat(fd, &st) != 0) {
        LOGE("hookLibrary: fstat failed");
        close(fd);
        return false;
    }
    LOGI("hookLibrary: opened file, size: %lld", (long long) st.st_size);

    std::vector<uint8_t> file(st.st_size);
    read(fd, file.data(), st.st_size);
    close(fd);

    auto *eh = reinterpret_cast<Elf64_Ehdr *>(file.data());
    auto *shdr = reinterpret_cast<Elf64_Shdr *>(
            file.data() + eh->e_shoff);

    const char *shstr = reinterpret_cast<const char *>(
            file.data() + shdr[eh->e_shstrndx].sh_offset);

    uint64_t chk_offset = 0;
    uint64_t sdp_offset = 0;
    uint64_t sdp_add_attr_offset = 0;
    uint64_t ble_set_enc_offset = 0;
    uint64_t ble_start_enc_offset = 0;
    uint64_t ble_link_enc_offset = 0;
    uint64_t l2ca_register_offset = 0;
    uint64_t l2cu_find_rcb_offset = 0;

    for (int i = 0; i < eh->e_shnum; ++i) {
        if (!strcmp(shstr + shdr[i].sh_name, ".gnu_debugdata")) {
            LOGI("hookLibrary: found .gnu_debugdata section");

            std::vector<uint8_t> compressed(file.begin() + shdr[i].sh_offset,
                                            file.begin() + shdr[i].sh_offset + shdr[i].sh_size);

            std::vector<uint8_t> decompressed;

            if (decompressXZ(compressed.data(), compressed.size(), decompressed)) {
                chk_offset = findSymbolOffset(decompressed, "l2c_fcr_chk_chan_modes");
                sdp_offset = findSymbolOffset(decompressed, "BTA_DmSetLocalDiRecord");

                // Stufe 2: Central-Pfad der LE-Verschluesselung. Die Namen sind gemangelt,
                // weil findSymbolOffset die Symtab-Strings durchsucht:
                //   btm_ble_set_encryption(RawAddress const&, tBTM_BLE_SEC_ACT, unsigned char)
                //   btm_ble_start_encrypt(RawAddress const&, bool, std::__1::array<unsigned char,16>*)
                //   btm_ble_link_encrypted(RawAddress const&, unsigned char)
                ble_set_enc_offset = findSymbolOffset(
                        decompressed, "_Z22btm_ble_set_encryptionRK10RawAddress16tBTM_BLE_SEC_ACTh");
                ble_start_enc_offset = findSymbolOffset(
                        decompressed,
                        "_Z21btm_ble_start_encryptRK10RawAddressbPNSt3__15arrayIhLm16EEE");
                ble_link_enc_offset =
                        findSymbolOffset(decompressed, "_Z22btm_ble_link_encryptedRK10RawAddressh");
                l2ca_register_offset = findSymbolOffset(
                        decompressed,
                        "_Z13L2CA_RegistertRK16tL2CAP_APPL_INFObP16tL2CAP_ERTM_INFOttt");
                l2cu_find_rcb_offset =
                        findSymbolOffset(decompressed, "_Z20l2cu_find_rcb_by_psmt");
            } else {
                LOGE("debugdata decompress failed");
            }

            break;
        }
    }

    if (!chk_offset) {
        LOGI("fallback dynsym chk");
        chk_offset = findSymbolOffsetDynsym(file, "l2c_fcr_chk_chan_modes");
    }

    if (!sdp_offset) {
        LOGI("fallback dynsym sdp");
        sdp_offset = findSymbolOffsetDynsym(file, "BTA_DmSetLocalDiRecord");
    }

    // SDP_AddAttribute ist im dynsym exportiert – kein debugdata-Umweg nötig.
    sdp_add_attr_offset = findSymbolOffsetDynsym(file, "SDP_AddAttribute");
    LOGI("SDP_AddAttribute offset: 0x%llx", (unsigned long long) sdp_add_attr_offset);

    uintptr_t base = getModuleBase(libname);

    if (!base) {
        LOGE("hookLibrary: getModuleBase failed");
        return false;
    }

    if (chk_offset) {
        void *target = reinterpret_cast<void *>(base + chk_offset);
        hook_func(target, (void *) fake_l2c_fcr_chk_chan_modes,
                  (void **) &original_l2c_fcr_chk_chan_modes);
        LOGI("hooked chk");
    }

    if (sdp_offset) {
        void *target = reinterpret_cast<void *>(base + sdp_offset);
        hook_func(target, (void *) fake_BTA_DmSetLocalDiRecord,
                  (void **) &original_BTA_DmSetLocalDiRecord);
        LOGI("hooked sdp");
    }

    if (sdp_add_attr_offset) {
        original_SDP_AddAttribute = reinterpret_cast<SdpAddAttributeType>(
                base + sdp_add_attr_offset);
        LOGI("resolved SDP_AddAttribute at %p",
             reinterpret_cast<void *>(original_SDP_AddAttribute));
    }

    // Stufe 2 – start_encrypt muss vor set_encryption installiert sein, weil
    // hookBtmBleSetEncryption den Original-Startpfad direkt und genau einmal aufruft.
    char offsets[160];
    snprintf(offsets, sizeof(offsets),
             "stage2 offsets: set_enc=0x%llx start_enc=0x%llx link_enc=0x%llx",
             (unsigned long long) ble_set_enc_offset,
             (unsigned long long) ble_start_enc_offset,
             (unsigned long long) ble_link_enc_offset);
    logToFile("%s", offsets);

    if (ble_start_enc_offset) {
        hook_func(reinterpret_cast<void *>(base + ble_start_enc_offset),
                  (void *) hookBtmBleStartEncrypt,
                  (void **) &original_btm_ble_start_encrypt);
        LOGI("hooked btm_ble_start_encrypt");
    }

    if (ble_link_enc_offset) {
        hook_func(reinterpret_cast<void *>(base + ble_link_enc_offset),
                  (void *) hookBtmBleLinkEncrypted,
                  (void **) &original_btm_ble_link_encrypted);
        LOGI("hooked btm_ble_link_encrypted");
    }

    if (ble_set_enc_offset) {
        hook_func(reinterpret_cast<void *>(base + ble_set_enc_offset),
                  (void *) hookBtmBleSetEncryption,
                  (void **) &original_btm_ble_set_encryption);
        LOGI("hooked btm_ble_set_encryption");
    }

    if (l2cu_find_rcb_offset) {
        original_l2cu_find_rcb_by_psm = reinterpret_cast<FnL2cuFindRcbByPsm>(
                base + l2cu_find_rcb_offset);
    }

    if (l2ca_register_offset && original_l2cu_find_rcb_by_psm) {
        hook_func(reinterpret_cast<void *>(base + l2ca_register_offset),
                  (void *) hook_L2CA_Register,
                  (void **) &original_L2CA_Register);
        logToFile("hooked L2CA_Register (PSM 31 ATT client support) reg=0x%llx find_rcb=0x%llx",
                  (unsigned long long) l2ca_register_offset,
                  (unsigned long long) l2cu_find_rcb_offset);
    }

    logToFile("stage2 installed: set_enc=%s start_enc=%s link_enc=%s stage2_flag=%s",
              ble_set_enc_offset ? "yes" : "no",
              ble_start_enc_offset ? "yes" : "no",
              ble_link_enc_offset ? "yes" : "no",
              fileExists(kStage2Flag) ? "present" : "absent");

    return chk_offset || sdp_offset || ble_set_enc_offset || ble_start_enc_offset;
}

static void on_library_loaded(const char *name, void *) {
    LOGI("on_library_loaded called with name: %s", name);

    if (strstr(name, "libbluetooth_jni.so")) {
        LOGI("Bluetooth JNI loaded");
        hookLibrary("libbluetooth_jni.so");
    }

    if (strstr(name, "libbluetooth_qti.so")) {
        LOGI("Bluetooth QTI loaded");
        hookLibrary("libbluetooth_qti.so");
    }
}

extern "C" [[gnu::visibility("default")]]
[[gnu::used]]
NativeOnModuleLoaded native_init(const NativeAPIEntries *entries) {
    LOGI("native_init called with entries: %p", entries);
    hook_func = (HookFunType) entries->hook_func;
    LOGI("LibrePodsNativeHook initialized, sdp hook enabled: %d",
         enableSdpHook.load(std::memory_order_relaxed));
    return on_library_loaded;
}

extern "C" JNIEXPORT void JNICALL
Java_me_kavishdevar_librepods_utils_NativeBridge_setSdpHook(JNIEnv *, jobject thiz,
                                                            jboolean enable) {
    LOGI("setSdpHook called with enable: %d", enable);
    enableSdpHook.store(enable, std::memory_order_relaxed);

    LOGI("sdp hook enabled: %d", enable);
}
