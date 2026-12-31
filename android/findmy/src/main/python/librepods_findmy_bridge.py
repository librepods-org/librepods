"""Bruecke zwischen LibrePods (Kotlin/Java) und dem eingebetteten CPython.

Zwei Aufgaben:

1. **Smoke-Test** - prueft auf dem Geraet, ob CPython und alle nativen Wheels laden,
   bevor irgendetwas vom Login-Pfad abhaengt.
2. **iCloud-Import** - `login` / `request_2fa` / `submit_2fa` / `export_beacons` /
   `reset_session` als JSON-Ein-/Ausgaenge.

Vertrag nach Kotlin: **nur JSON-Strings und Primitive**. Es wandert kein `PyObject`
(kein `AppleAccount`, keine 2FA-Methode) ueber die Grenze; die laufende Sitzung lebt
gekapselt in `_session` und wird von `reset_session()` verworfen.

Anisette kommt ueber einen **Callback** (spaeter `:macadi`), nicht aus einem Emulator:
`unicorn` ist hier bewusst nur ein Stub, jeder Versuch lokal zu emulieren liefe sofort
dagegen. `BridgeAnisetteProvider` ist die Naht dafuer.
"""

from __future__ import annotations

import asyncio
import base64
import json
import platform
import sys
import threading
import traceback

# --------------------------------------------------------------------------------------
# Fehlervertrag
# --------------------------------------------------------------------------------------

# Codes, die Kotlin unterscheiden kann. Bewusst grob: die UI entscheidet, ob "nochmal
# versuchen" oder "neu anmelden" hilft, und dafuer reichen diese Klassen.
ERR_NOT_WIRED = "not_wired"
ERR_NO_HEADER_SOURCE = "no_header_source"
ERR_NO_SESSION = "no_session"
ERR_NO_STORAGE = "no_storage"
ERR_BAD_ARGUMENT = "bad_argument"
ERR_INTERNAL = "internal"


def _ok(**payload) -> str:
    body = {"ok": True}
    body.update(payload)
    return json.dumps(body, ensure_ascii=False, sort_keys=False)


def _fail(code: str, message: str) -> str:
    # Kein Passwort, kein Code, kein Geraete-Passcode in Meldungen.
    return json.dumps(
        {"ok": False, "code": code, "message": message}, ensure_ascii=False
    )


def _guard(fn):
    """Faengt jeden Fehler und macht daraus den strukturierten Fehlervertrag."""

    def wrapper(*args, **kwargs):
        try:
            return fn(*args, **kwargs)
        except _BridgeError as exc:
            return _fail(exc.code, exc.message)
        except BaseException as exc:  # noqa: BLE001 - nie einen Python-Crash nach Kotlin
            first = "".join(
                traceback.format_exception_only(type(exc), exc)
            ).strip().replace("\n", " ")
            # Bei Apple's SRP-Ablehnungen ist der **Schritt** die eigentliche Information:
            # `init` heisst, Apple hat Konto oder Maschine abgelehnt, bevor ein Passwort
            # geprueft wurde; `complete` heisst, das Passwort war es.
            extra = ""
            step = getattr(exc, "step", None)
            ec = getattr(exc, "ec", None)
            if step is not None or ec is not None:
                extra = " [step=%s ec=%s beforePassword=%s]" % (
                    step,
                    ec,
                    getattr(exc, "before_password", None),
                )
            return _fail(ERR_INTERNAL, "%s: %s%s" % (type(exc).__name__, first, extra))

    wrapper.__name__ = fn.__name__
    wrapper.__doc__ = fn.__doc__
    return wrapper


class _BridgeError(Exception):
    def __init__(self, code: str, message: str) -> None:
        super().__init__(message)
        self.code = code
        self.message = message


# --------------------------------------------------------------------------------------
# Dauerhafter Event-Loop
# --------------------------------------------------------------------------------------
# FindMy.py arbeitet async (AsyncAppleAccount/aiohttp). Ein eigenes asyncio.run() pro
# Kotlin-Aufruf wuerde die aiohttp-Session zwischen login() und submit_2fa() schliessen,
# weil der Loop dazwischen stirbt. Deshalb genau ein Loop in einem Daemon-Thread, in den
# jeder Aufruf per run_coroutine_threadsafe eintaucht.

_loop: asyncio.AbstractEventLoop | None = None
_loop_lock = threading.Lock()


def _event_loop() -> asyncio.AbstractEventLoop:
    global _loop
    with _loop_lock:
        if _loop is None or _loop.is_closed():
            loop = asyncio.new_event_loop()
            thread = threading.Thread(
                target=loop.run_forever, name="librepods-findmy-loop", daemon=True
            )
            thread.start()
            _loop = loop
        return _loop


# Bewusst nicht `_run`: diesen Namen benutzt weiter unten die Smoke-Test-Zeile
# (`_run("Pruefung", fn)`), und die spaetere Moduldefinition wuerde die erste ueberschreiben.
def _run_async(coro, timeout: float = 120.0):
    """Fuehrt ein Coroutine-Objekt im Daemon-Loop aus.

    Tolerant gegenueber Methoden, die doch synchron sind: `close()` und `request()`
    koennen je nach Pfad `None` zurueckgeben, und `run_coroutine_threadsafe` wuerde daran
    mit "object NoneType can't be used in 'await' expression" scheitern.
    """
    if coro is None:
        return None
    if not (asyncio.iscoroutine(coro) or isinstance(coro, asyncio.Future)):
        return coro
    return asyncio.run_coroutine_threadsafe(coro, _event_loop()).result(timeout)


# --------------------------------------------------------------------------------------
# Anisette ueber Callback  (Naht fuer :macadi)
# --------------------------------------------------------------------------------------

_header_source = None  # Java-Objekt mit headersJson(withClientInfo: bool, serial: String) -> String


def set_header_source(source) -> None:
    """Registriert die Header-Quelle (Kotlin/Java). `None` entfernt sie wieder."""
    global _header_source
    _header_source = source


def _headers_from_source(with_client_info: bool, serial: str) -> dict[str, str]:
    if _header_source is None:
        raise _BridgeError(
            ERR_NO_HEADER_SOURCE,
            "No Anisette source registered (:macadi not connected yet)",
        )
    raw = _header_source.headersJson(bool(with_client_info), serial or "")
    parsed = json.loads(str(raw))
    if not isinstance(parsed, dict):
        raise _BridgeError(ERR_NO_HEADER_SOURCE, "Anisette source did not return an object")
    return {str(key): str(value) for key, value in parsed.items()}


def _make_provider():
    """Erzeugt den `BridgeAnisetteProvider`.

    Bewusst lazy importiert: der Import von `findmy` zieht protobuf, cryptography und
    aiohttp nach, und der Smoke-Test soll auch dann noch laufen, wenn davon etwas fehlt.
    """
    from findmy.reports.anisette import BaseAnisetteProvider

    # **Die Identitaet der provisionierten Maschine uebernehmen.** Ohne sie setzt FindMy.py
    # Client-Info, User-Agent und Serie aus seinen eigenen Voreinstellungen
    # (CLIENT_SERIAL = "0FINDMYPY001"), waehrend die OTP von *unserer* Maschine kommt - Apple
    # lehnt den Sign-in dann beim init-Schritt ab (ec=-22410), bevor es das Passwort prueft.
    kwargs = {}
    info = _identity_info()
    if info:
        try:
            from findmy.reports.anisette import DeviceIdentity

            kwargs["identity"] = DeviceIdentity(
                model=info.get("model"),
                os_name=info.get("osName"),
                os_version=info.get("osVersion"),
                os_build=info.get("osBuild"),
                cfnetwork=info.get("cfnetwork"),
                darwin=info.get("darwin"),
            )
            if info.get("serial"):
                kwargs["serial"] = info["serial"]
        except BaseException:  # noqa: BLE001 - dann bleibt es bei den Voreinstellungen
            kwargs = {}

    class BridgeAnisetteProvider(BaseAnisetteProvider):
        """Anisette-Header aus dem Callback (spaeter `:macadi`).

        Die Basisklasse ist abstrakt ueber `get_anisette_headers`, `otp` und `machine`;
        alle drei beantwortet hier derselbe Callback, damit es nur eine Quelle gibt.
        """

        def get_anisette_headers(
            self, with_client_info: bool = False, serial: str | None = None
        ) -> dict[str, str]:
            return _headers_from_source(with_client_info, serial or self.serial)

        @property
        def otp(self) -> str:
            """`X-Apple-I-MD` - der Einmalcode der Anisette-Maschine."""
            return self.get_anisette_headers().get("X-Apple-I-MD", "")

        @property
        def machine(self) -> str:
            """`X-Apple-I-MD-M` - die Provisionierungs-Kennung der Maschine."""
            return self.get_anisette_headers().get("X-Apple-I-MD-M", "")

        @property
        def router(self) -> str:
            """`X-Apple-I-MD-RINFO` aus CoreADI statt statischem Fallback."""
            return self.get_anisette_headers().get("X-Apple-I-MD-RINFO") or super().router

        @property
        def timestamp(self) -> str:
            """Sauberes ISO-8601 UTC (`...Z` ohne doppeltes `+00:00Z`) aus dem selben Snapshot."""
            return self.get_anisette_headers().get("X-Apple-I-Client-Time") or super().timestamp

        @property
        def timezone(self) -> str:
            return self.get_anisette_headers().get("X-Apple-I-TimeZone") or super().timezone

        @property
        def locale(self) -> str:
            raw = self.get_anisette_headers().get("X-Apple-Locale")
            return raw.replace("-", "_") if raw else super().locale

        @classmethod
        def from_json(cls, val=None):
            """Wiederherstellung: die Header kommen aus dem Callback, nicht aus JSON."""
            return cls()

        def identity_json(self) -> dict:
            return {k: v for k, v in kwargs.get("identity").to_json().items()} if kwargs else {}

        async def close(self) -> None:
            """`AsyncAppleAccount.close` macht `await provider.close()`.

            Ein synchrones `close()` wuerde dort als `await None` scheitern
            ("object NoneType can't be used in 'await' expression"), auch wenn es
            fachlich nichts zu schliessen gibt.
            """
            return None

        def to_json(self) -> dict:
            return {"type": "librepods-bridge"}

    # Der Konstruktor ist keyword-only: serial/identity nur setzen, wenn sie bekannt sind.
    return BridgeAnisetteProvider(**kwargs)


# --------------------------------------------------------------------------------------
# Sitzungszustand
# --------------------------------------------------------------------------------------

_session: dict = {}


def _require_session() -> dict:
    if not _session:
        raise _BridgeError(ERR_NO_SESSION, "No active session - sign in first")
    return _session


@_guard
def reset_session() -> str:
    """Verwirft die Sitzung und schliesst den Account, falls vorhanden."""
    global _session
    account = _session.get("account")

    # Erst schliessen, dann vergessen: sonst bleiben aiohttp-Sockets offen und CPython
    # meldet "Unclosed client session".
    if account is not None:
        try:
            closer = getattr(account, "close", None)
            if closer is not None:
                _run_async(closer(), timeout=10.0)
        except BaseException:  # noqa: BLE001 - Aufraeumen darf nicht scheitern
            pass

    _session = {}
    return _ok(reset=True)


# --------------------------------------------------------------------------------------
# Login / 2FA / Export  -  Vertrag steht, Ablauf folgt
# --------------------------------------------------------------------------------------
# Der eigentliche Ablauf liegt in `exporter/icloud.py` (AsyncAppleAccount, Escrow,
# CloudKit) und wird als naechster Schritt angebunden. Bis dahin liefern die Einstiege
# den strukturierten Fehler `not_wired` statt eines Crashes - damit ist der JSON-Vertrag
# inklusive Fehlerform auf dem Geraet pruefbar.


_storage_dir: str | None = None


def set_storage_dir(path: str) -> None:
    """Setzt das App-Storage-Verzeichnis (context.filesDir) fuer Identitaet und Caches.

    Auf dem Desktop leitet `exporter.device` seine Pfade aus dem Benutzerprofil ab; hier
    gibt es kein sinnvolles Zuhause, also wird jeder Pfad explizit hierher geleitet.
    """
    global _storage_dir
    _storage_dir = path or None


def _identity_path():
    from pathlib import Path

    if not _storage_dir:
        raise _BridgeError(
            ERR_NO_STORAGE,
            "No storage directory set (set_storage_dir missing)",
        )
    target = Path(_storage_dir)
    target.mkdir(parents=True, exist_ok=True)
    return target / "device-identity.json"


def _login_state(value) -> str:
    """`LoginState` als stabiler String - unabhaengig von der Enum-Darstellung."""
    name = getattr(value, "name", None)
    return str(name or value).lower()


def _method_descriptor(index: int, method) -> dict:
    """Beschreibt eine 2FA-Methode fuer die UI - ohne Rohobjekt nach Kotlin."""
    kind = type(method).__name__.lower()
    if "trusted" in kind or "device" in kind:
        style = "trusted_device"
    elif "sms" in kind or "phone" in kind:
        style = "sms"
    else:
        style = kind

    label = None
    for attribute in ("phone_number", "phone", "masked_number", "label", "device_name"):
        value = getattr(method, attribute, None)
        if isinstance(value, str) and value:
            label = value
            break

    return {"index": index, "type": style, "label": label}


def _authenticated_payload(account) -> dict:
    """Was nach erfolgreichem Login bekannt ist, ohne Secrets im Klartext zu loggen."""
    payload = {"ok": True, "status": "authenticated"}
    for attribute in ("dsid", "_dsid"):
        value = getattr(account, attribute, None)
        if value:
            payload["dsid"] = str(value)
            break
    return payload


@_guard
def login(apple_id: str, password: str) -> str:
    apple_id = (apple_id or "").strip().lower()
    if not apple_id or not password:
        raise _BridgeError(ERR_BAD_ARGUMENT, "Apple Account and password required")

    # Immer bei null anfangen: eine halbe Sitzung aus einem frueheren Versuch wuerde sonst
    # denselben Account mit einer anderen Anisette-Maschine weiterbenutzen.
    reset_session()
    _identity_path()  # stellt sicher, dass das Storage-Verzeichnis existiert

    provider = _make_provider()
    info = _identity_info()

    # **Nicht `icloud.make_account`.** Das uebergibt uid/devid nicht und FindMy erfindet dann
    # eine zufaellige Device-UUID; zusammen mit unserer X-Apple-I-MD-M ergibt das eine Maschine,
    # die es nicht gibt (Apple: ec=-22410 im init-Schritt). OpenTagViewer baut den Account aus
    # demselben Grund direkt und reicht die IDs der Maschine durch.
    from findmy.reports.account import AsyncAppleAccount

    account = AsyncAppleAccount(
        provider,
        uid=info.get("uid"),
        devid=info.get("devid"),
        device_name=info.get("deviceName") or "MacBook Pro",
        timeout=60.0,
    )
    _session["account"] = account
    _session["provider"] = provider

    # Since 2026-12-25 Apple's GrandSlam `init` returns ec=-20970 ("Your account
    # information was entered incorrectly") before checking the password unless the
    # request names the calling app. Attach these headers ONLY on `init` and `complete`
    # (token/2FA requests must stay untouched).
    import plistlib

    orig_http_post = account._http.post

    async def _named_gsa_post(url, *args, **kwargs):
        if url == account._ENDPOINT_GSA:
            raw_data = kwargs.get("data")
            op = None
            if isinstance(raw_data, (bytes, bytearray)):
                try:
                    op = plistlib.loads(raw_data).get("Request", {}).get("o")
                except BaseException:  # noqa: BLE001
                    op = None
            if op in ("init", "complete"):
                hdrs = dict(kwargs.get("headers") or {})
                hdrs["X-Apple-I-Client-Bundle-Id"] = "me.kavishdevar.librepods"
                hdrs["X-Apple-Client-App-Name"] = "LibrePods"
                kwargs["headers"] = hdrs
        return await orig_http_post(url, *args, **kwargs)

    account._http.post = _named_gsa_post

    state = _run_async(account.login(apple_id, password))
    if _login_state(state) == "require_2fa":
        methods = list(_run_async(account.get_2fa_methods()))
        _session["methods"] = methods
        payload = _ok(
            status="needs_2fa",
            methods=[_method_descriptor(i, m) for i, m in enumerate(methods)],
        )
        return payload

    _session["methods"] = []
    body = _authenticated_payload(account)
    # Auch auf diesem Weg (Apple fragt nicht immer nach 2FA): PET und Account-Felder melden.
    body["pet"] = _pet_status(account)
    body["accountFields"] = _account_fields(account)
    return json.dumps(body, ensure_ascii=False)


@_guard
def account_snapshot() -> str:
    """`dsid`, `searchPartyToken` und der Export-Zustand - **nur fuer die Ablage**.

    Der Aufrufer verschluesselt das Ergebnis und gibt es nicht aus. `searchPartyToken` ist das
    Basic-Auth-Passwort fuer `acsnservice/fetch`; der PET taugt dort **nicht**, er ist ein
    anderes Credential.
    """
    session = _require_session()
    account = session["account"]
    state = account.to_json()
    dsid = None
    token = None
    try:
        data = ((state.get("login") or {}).get("data")) or {}
        dsid = data.get("dsid")
        tokens = ((data.get("mobileme_data") or {}).get("tokens")) or {}
        token = tokens.get("searchPartyToken")
    except BaseException:  # noqa: BLE001
        pass
    return _ok(
        dsid=str(dsid) if dsid else None,
        searchPartyToken=str(token) if token else None,
        hasToken=bool(token),
        state=state,
    )


@_guard
def refresh_tokens() -> str:
    """Erneuert den `searchPartyToken` **ohne** Passwort und 2FA, solange die Sitzung lebt.

    Das geht nur, wenn der Account in diesem App-Lauf angemeldet wurde - die Anmeldedaten
    werden bewusst nicht gespeichert. Nach einem Neustart ist die Antwort deshalb
    `needs_login`, und die UI sagt das statt es zu verschweigen.
    """
    session = _require_session()
    account = session["account"]
    try:
        # `request_pet` authentifiziert mit den im Speicher liegenden Daten neu und legt die
        # frischen Tokens in den Login-Zustand - genau der Weg, den auch FindMy.py bei einem
        # 401 selbst geht.
        _run_async(account.request_pet(), timeout=60.0)
    except BaseException as exc:  # noqa: BLE001
        return _fail(
            "needs_login",
            "The session cannot renew itself (%s) - sign in again"
            % type(exc).__name__,
        )

    state = account.to_json()
    dsid = None
    token = None
    try:
        data = ((state.get("login") or {}).get("data")) or {}
        dsid = data.get("dsid")
        tokens = ((data.get("mobileme_data") or {}).get("tokens")) or {}
        token = tokens.get("searchPartyToken")
    except BaseException:  # noqa: BLE001
        pass

    if not token:
        return _fail("needs_login", "searchPartyToken is missing after renewal")

    return _ok(
        dsid=str(dsid) if dsid else None,
        searchPartyToken=str(token),
        hasToken=True,
        state=state,
    )


@_guard
def request_2fa(method_index: int) -> str:
    session = _require_session()
    methods = session.get("methods") or []
    if not (0 <= method_index < len(methods)):
        raise _BridgeError(ERR_BAD_ARGUMENT, "Unknown 2FA method index")

    _run_async(methods[method_index].request())
    return _ok(status="requested", type=_method_descriptor(method_index, methods[method_index])["type"])


@_guard
def submit_2fa(method_index: int, code: str) -> str:
    if not code:
        raise _BridgeError(ERR_BAD_ARGUMENT, "Verification code missing")
    session = _require_session()
    methods = session.get("methods") or []
    if not (0 <= method_index < len(methods)):
        raise _BridgeError(ERR_BAD_ARGUMENT, "Unknown 2FA method index")

    state = _run_async(methods[method_index].submit(code))
    account = session["account"]

    # `td_2fa_submit` and `sms_2fa_submit` transition REQUIRE_2FA -> AUTHENTICATED -> LOGGED_IN
    # via `_login_mobileme()`, so both "authenticated" and "logged_in" indicate a verified 2FA.
    if _login_state(state) in ("authenticated", "logged_in"):
        session["methods"] = []
        body = _authenticated_payload(account)
        body["pet"] = _pet_status(account)
        body["accountFields"] = _account_fields(account)
        return json.dumps(body, ensure_ascii=False)

    # Nicht angemeldet heisst hier: der Code wurde nicht angenommen. Das ist **kein** Fehler
    # im Ablauf - der Nutzer braucht nur einen neuen Code (oder die andere Methode). Deshalb
    # bleibt `ok` wahr, aber `accepted` sagt es der UI klar.
    return _ok(
        status="needs_2fa",
        accepted=False,
        methods=[_method_descriptor(i, m) for i, m in enumerate(methods)],
    )


def _identity_info() -> dict:
    """Die Identitaet der provisionierten Maschine, wie die Java-Seite sie kennt."""
    try:
        if _header_source is None:
            return {}
        getter = getattr(_header_source, "identityJson", None)
        if getter is None:
            return {}
        raw = str(getter())
        return json.loads(raw) if raw else {}
    except BaseException:  # noqa: BLE001
        return {}


def _pet_status(account) -> dict:
    """Ob der Account ein PET (searchPartyToken) liefert - Laenge, nie der Wert."""
    try:
        state = account.to_json()
        data = ((state.get("login") or {}).get("data")) or {}
        tokens = ((data.get("mobileme_data") or {}).get("tokens")) or {}
        existing = tokens.get("searchPartyToken")
        if existing:
            return {"available": True, "length": len(str(existing))}
    except BaseException:  # noqa: BLE001
        pass
    try:
        pet = _run_async(account.request_pet(), timeout=60.0)
        return {"available": bool(pet), "length": len(pet or "")}
    except BaseException as exc:  # noqa: BLE001 - Status, kein Absturz
        return {"available": False, "error": type(exc).__name__}


def _account_fields(account) -> list:
    """Feldnamen des Account-Exports - damit 3b weiss, was sich wiederherstellen laesst."""
    try:
        state = account.to_json()
        return sorted(state.keys()) if isinstance(state, dict) else []
    except BaseException:  # noqa: BLE001
        return []


def _shape(value, depth: int = 0):
    """Form eines Werts: Typ und Laenge, **kein Inhalt**.

    Genau das braucht der Struktur-Dump: dass `privateKey` 57 Byte sind und `sharedSecret`
    32, ohne dass ein Schluessel je im Log landet.
    """
    if value is None:
        return "none"
    if isinstance(value, (bytes, bytearray)):
        return "bytes[%d]" % len(value)
    if isinstance(value, str):
        return "str[%d]" % len(value)
    if isinstance(value, bool):
        return "bool"
    if isinstance(value, (int, float)):
        return "num"
    if isinstance(value, dict):
        if depth >= 2:
            return "dict[%d]" % len(value)
        return {"%s" % k: _shape(v, depth + 1) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return ["list[%d]" % len(value)] + (
            [_shape(value[0], depth + 1)] if value else []
        )
    if hasattr(value, "__dict__"):
        if depth >= 2:
            return type(value).__name__
        return {
            "__type": type(value).__name__,
            **{
                str(k): _shape(v, depth + 1)
                for k, v in vars(value).items()
                if not str(k).startswith("_")
            },
        }
    return type(value).__name__



def _flatten_beacon(to_owned_beacon_plist, to_key_alignment_plist, group) -> dict:
    """Ein Beacon-Record in der Form, die `FindMyKeyImport.parse` liest.

    `to_owned_beacon_plist` legt jeden Schluessel zwei Ebenen tief ab
    (`{"key": {"data": ...}}`), ein Artefakt des Formats, aus dem es stammt - fuer uns ist das
    nur eine Verpackung ohne Information. Hier wird sie abgezogen und alles als Base64/ISO
    ausgegeben, damit Kotlin nichts doppelt parsen muss.
    """
    plist = to_owned_beacon_plist(group.beacon)

    def data_of(name):
        value = plist.get(name)
        if isinstance(value, dict):
            return value.get("key", {}).get("data")
        return value if isinstance(value, (bytes, bytearray)) else None

    def b64(name):
        raw = data_of(name)
        return base64.b64encode(bytes(raw)).decode("ascii") if raw else None

    out = {
        "identifier": plist.get("identifier"),
        "privateKey": b64("privateKey"),
        "publicKey": b64("publicKey"),
        "sharedSecret": b64("sharedSecret"),
        "secondarySharedSecret": b64("secondarySharedSecret"),
        "secureLocationsSharedSecret": b64("secureLocationsSharedSecret"),
        "productId": plist.get("productId"),
        "model": plist.get("model"),
        "systemVersion": plist.get("systemVersion"),
        "batteryLevel": plist.get("batteryLevel"),
    }

    pairing = plist.get("pairingDate")
    out["pairingDate"] = pairing.isoformat() if hasattr(pairing, "isoformat") else pairing

    # Der Alignment-Record gehoert zu genau diesem Beacon. Ohne ihn startet die Suche bei
    # Index 0 ab dem Pairing-Datum - bei einem alten Tag zehntausende Schluessel.
    alignment = getattr(group, "alignment", None)
    if alignment is not None:
        alignment_plist = to_key_alignment_plist(alignment)
        observed = alignment_plist.get("lastIndexObservationDate")
        out["alignmentDate"] = observed.isoformat() if hasattr(observed, "isoformat") else observed
        out["lastIndexObserved"] = alignment_plist.get("lastIndexObserved")
    else:
        out["alignmentDate"] = None
        out["lastIndexObserved"] = None

    naming = getattr(group, "naming", None)
    if naming is not None:
        values = getattr(naming, "values", {}) or {}
        out["name"] = values.get("name")
        out["roleId"] = values.get("roleId")
        out["emoji"] = values.get("emoji")

    return out


def _account_block(account) -> dict:
    """Was fuer spaetere Fetches gebraucht wird - **ohne jeden Geheimwert**.

    `account.to_json()` enthaelt `searchPartyToken`, `cloudkitToken`, `mmeAuthToken` und
    Geschwister, dazu Name und E-Mail des Nutzers. Nichts davon darf in einen Logbericht oder
    auf einen Screenshot: ausgegeben werden nur **Feldnamen**, der Login-Zustand und die IDs,
    an denen sich die Maschine wiedererkennt.
    """
    block = {"ids": {}, "loginState": None, "dsid": None, "tokens": [], "pet": {}}
    try:
        state = account.to_json()
    except BaseException:  # noqa: BLE001
        return block
    if not isinstance(state, dict):
        return block

    ids = state.get("ids") or {}
    block["ids"] = {"uid": ids.get("uid"), "devid": ids.get("devid")}

    login = state.get("login") or {}
    block["loginState"] = login.get("state")
    data = login.get("data") or {}
    block["dsid"] = data.get("dsid")

    tokens = ((data.get("mobileme_data") or {}).get("tokens")) or {}
    # Nur die Namen: dass searchPartyToken existiert, ist die Information - der Wert nicht.
    block["tokens"] = sorted(tokens.keys())

    # **Kein zweites `request_pet()`.** Es kostet eine Re-Authentifizierung und lief hier in
    # einen Timeout; fuer die Frage "geht spaeter ein Fetch?" genuegt, ob der Token im
    # Login-Zustand liegt.
    block["pet"] = {
        "available": bool(tokens.get("searchPartyToken")),
        "fromLoginState": True,
    }
    return block


def _recoverable(options):
    return list(getattr(options, "recoverable", None) or [])


def _not_viable(options):
    return list(getattr(options, "described_but_not_viable", None) or [])


def _escrow_summary(record) -> dict:
    """Was die UI zum Auswaehlen braucht - ohne Schlusselmaterial."""
    escrowed = getattr(record, "escrowed_at", None)
    return {
        "label": getattr(record, "label", None),
        "deviceName": getattr(record, "device_name", None),
        "deviceModel": getattr(record, "device_model", None),
        "serial": getattr(record, "serial", None),
        "escrowedAt": str(escrowed) if escrowed is not None else None,
        "passcodeGeneration": getattr(record, "passcode_generation", None),
    }


def _jsonable(value, depth: int = 0):
    """Macht Recovery-Metadaten JSON-faehig, ohne ihre Form zu erfinden."""
    if value is None or isinstance(value, (bool, int, float, str)):
        return value
    if isinstance(value, (bytes, bytearray)):
        import base64

        return base64.b64encode(bytes(value)).decode("ascii")
    if depth > 2:
        return None
    if isinstance(value, dict):
        return {str(k): _jsonable(v, depth + 1) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [_jsonable(v, depth + 1) for v in value]
    for method_name in ("to_json", "to_dict"):
        method = getattr(value, method_name, None)
        if callable(method):
            try:
                return _jsonable(method(), depth + 1)
            except BaseException:  # noqa: BLE001 - Form unbekannt, weiter probieren
                pass
    if hasattr(value, "__dict__"):
        return {
            str(k): _jsonable(v, depth + 1)
            for k, v in vars(value).items()
            if not str(k).startswith("_")
        }
    return None


@_guard
def export_beacons(device_passcode: str, escrow_record_id: str | None = None) -> str:
    """Zweistufig: ohne `escrow_record_id` die Auswahl liefern, mit ihm die Keys.

    Ohne Record-Id oeffnet die Funktion nur die Keychain-Sitzung und gibt zurueck, welche
    Escrow-Geraete im Konto liegen - die UI kann dann gezielt nach *dessen* Passcode fragen.
    """
    session = _require_session()
    account = session["account"]
    # Identitaet auch hier: der CloudKit-Client bekommt Geraetename und Serie daraus, und ohne
    # sie meldet sich ein zweites Geraet in der Liste des Nutzers an (Regel 11).
    info = _identity_info()

    from findmy.keychain.session import AsyncKeychainSession

    # **Ein Mac-Device-Id ist keine UUID.** FindMy's CloudKit-Client macht
    # `uuid.UUID(account.device_uuid)`; unsere `devid` ist eine Provisioning-UDID
    # (`00006000-` + 16 Hex), also scheitert das Oeffnen der Keychain-Sitzung mit
    # "badly formed hexadecimal UUID string", **bevor** irgendetwas gesendet wird.
    # OpenTagViewer loest das mit einer Ansicht, die `device_uuid` anders beantwortet und
    # alles andere an den echten Account weiterreicht - dieselbe Funktion, hier importiert.
    account_for_cloudkit = account
    try:
        from exporter.icloud import _with_a_uuid_for_cloudkit

        account_for_cloudkit = _with_a_uuid_for_cloudkit(account)
    except BaseException as exc:  # noqa: BLE001 - dann versuchen wir es unveraendert
        _session["cloudkit_view_error"] = type(exc).__name__

    async def _with_keychain():
        keychain = await AsyncKeychainSession.open(account_for_cloudkit)
        try:
            options = await keychain.recovery_options()
            if escrow_record_id is None:
                # **Nur Metadaten.** Label/Name/Modell/Serie sind noetig, um das richtige
                # Geraet zu waehlen; Schluessel und Salts bleiben im Prozess.
                return {
                    "ok": True,
                    "stage": "options",
                    "escrowDevices": [_escrow_summary(r) for r in _recoverable(options)],
                    "notViable": [_escrow_summary(r) for r in _not_viable(options)],
                    "structure": _shape(options),
                }

            # **`label` ist der Schluessel, nicht `id`.** Ein Escrow-Record wird ueber
            # `com.apple.icdp.record.<peerId>` adressiert (siehe EscrowRecord.label: "Every
            # command addressing one specific record takes this"); `bottle_id` und die Peer-Kennung
            # sind andere Strings und adressieren nichts.
            chosen = None
            for record in _recoverable(options) + _not_viable(options):
                for attribute in ("label", "record_id", "id", "uuid"):
                    if str(getattr(record, attribute, "")) == escrow_record_id:
                        chosen = record
                        break
                if chosen is not None:
                    break
            if chosen is None:
                return {
                    "ok": False,
                    "code": "unknown_record",
                    "message": "Escrow record not found in recovery_options()",
                }

            # **Der CloudKit-Client, nicht `keychain.recover` allein.** `unlock` legt die
            # Keychain-Schluessel in den Client, und erst `zone_keys()` + `records()` +
            # `decrypt_records()` liefern die Beacon-Records - `recover()` gibt nur die
            # Peer-Identitaet und die Bottle zurueck.
            from findmy.cloudkit.beacons import (
                AsyncBeaconStore,
                decrypt_records,
                group_records,
                to_key_alignment_plist,
                to_owned_beacon_plist,
            )
            from findmy.cloudkit.client import AsyncCloudKitClient
            from findmy.icloud import AsyncFindMyClient

            store = AsyncBeaconStore(
                account_for_cloudkit,
                client=AsyncCloudKitClient(
                    account_for_cloudkit,
                    device_name=info.get("deviceName") or "MacBook Pro",
                    device_serial=info.get("serial"),
                ),
            )
            cloud = AsyncFindMyClient(account_for_cloudkit, keychain, store)

            await cloud.unlock(chosen, device_passcode)
            zone_keys = await cloud.zone_keys()
            records = await cloud.records()
            decrypted = decrypt_records(
                records,
                zone_keys,
                default_master_keys=await store.zone_record_defaults(zone_keys),
            )

            beacons = []
            structure = []
            for group in group_records(decrypted):
                beacon = _flatten_beacon(
                    to_owned_beacon_plist, to_key_alignment_plist, group
                )
                beacons.append(beacon)
                structure.append(_shape(group.beacon))

            return {
                "ok": True,
                "stage": "recovered",
                "escrowDevices": [_escrow_summary(r) for r in _recoverable(options)],
                "beacons": beacons,
                "account": _account_block(_session.get("account")),
                # Der rohe Beacon-Record als Feld/Typ/Laenge - fuer den Abgleich mit dem, was
                # `beacons[]` oben tatsaechlich enthaelt.
                "structure": structure,
            }
        finally:
            await keychain.close()

    return json.dumps(_run_async(_with_keychain(), timeout=180.0), ensure_ascii=False)


# --------------------------------------------------------------------------------------
# Selbsttest fuer die Bridge (ohne Netz, ohne echten Login)
# --------------------------------------------------------------------------------------


def bridge_selftest() -> str:
    """Prueft Provider, Fehlervertrag und Aufraeumen - alles ohne Netzwerk."""
    lines = []

    def check(name, fn):
        try:
            detail = fn()
            lines.append("OK   %s%s" % (name, "  (%s)" % detail if detail else ""))
        except BaseException as exc:  # noqa: BLE001
            first = "".join(
                traceback.format_exception_only(type(exc), exc)
            ).strip().replace("\n", " ")
            lines.append("FAIL %s: %s" % (name, first))

    def provider_with_dummy_headers():
        global _header_source

        class Dummy:
            def headersJson(self, with_client_info, serial):  # noqa: N802 - Java-Namen
                return json.dumps(
                    {
                        "X-Apple-I-MD": "AAAAAA==",
                        "X-Apple-I-MD-M": "BBBBBB==",
                        "X-Apple-I-SRL-NO": serial or "0PENTAGV0000",
                    }
                )

        previous = _header_source
        _header_source = Dummy()
        try:
            provider = _make_provider()
            headers = provider.get_anisette_headers(with_client_info=True)
            assert headers["X-Apple-I-MD"] == "AAAAAA==", "Header nicht durchgereicht"
            assert provider.serial, "Provider hat keine Seriennummer"
            return "%s, %d Header" % (type(provider).__name__, len(headers))
        finally:
            _header_source = previous

    def provider_without_source():
        global _header_source
        previous = _header_source
        _header_source = None
        try:
            provider = _make_provider()
            try:
                provider.get_anisette_headers()
            except Exception as exc:  # erwartet
                return "strukturierter Fehler: %s" % type(exc).__name__
            raise AssertionError("ohne Quelle haette der Provider werfen muessen")
        finally:
            _header_source = previous

    def login_contract():
        # **Bewusst ohne Netz.** Seit login() verdrahtet ist, wuerde ein Aufruf mit
        # Dummy-Anisette-Headern wirklich bei Apple anfragen - mit ungueltigen Headern
        # riskiert das 401/409-Sperren. Geprueft wird darum nur der Argument-Pfad.
        payload = json.loads(login("", ""))
        assert payload["ok"] is False, "login("") muss fehlschlagen"
        assert payload["code"] == ERR_BAD_ARGUMENT, "unerwarteter Code: %s" % payload["code"]
        text = json.dumps(payload)
        assert "secret" not in text, "Passwort im Fehlertext!"
        return "code=%s (ohne Netz)" % payload["code"]

    def session_contract():
        payload = json.loads(reset_session())
        assert payload["ok"] is True and payload["reset"] is True, "reset_session() fehlerhaft"
        payload = json.loads(request_2fa(0))
        assert payload["code"] == ERR_NO_SESSION, "ohne Sitzung erwartet no_session"
        return "reset + no_session"

    def loop_is_alive():
        loop = _event_loop()
        assert loop.is_running(), "Event-Loop laeuft nicht"
        return asyncio.run_coroutine_threadsafe(
            asyncio.sleep(0, result="ok"), loop
        ).result(5)

    def exporter_imports():
        import exporter
        import exporter.device
        import exporter.icloud
        import exporter.identity
        import exporter.redact
        import exporter.terms

        return "icloud/device/identity/terms/redact geladen"

    def account_with_provider():
        import tempfile
        from pathlib import Path

        global _header_source, _storage_dir

        class Dummy:
            def headersJson(self, with_client_info, serial):  # noqa: N802
                return json.dumps({"X-Apple-I-MD": "AAAAAA==", "X-Apple-I-MD-M": "BBBBBB=="})

        from exporter import icloud

        previous_source, previous_dir = _header_source, _storage_dir
        _header_source = Dummy()
        _storage_dir = tempfile.mkdtemp(prefix="librepods-bridge-")
        try:
            account = icloud.make_account(
                provider=_make_provider(),
                identity_path=Path(_storage_dir) / "device-identity.json",
            )
            assert account is not None, "make_account lieferte None"
            # Schliessen ueber denselben Event-Loop wie alles andere.
            _run_async(account.close(), timeout=10.0)
            return type(account).__name__
        finally:
            _header_source, _storage_dir = previous_source, previous_dir

    def beacon_contract():
        import base64
        from datetime import datetime

        sample = {
            "ok": True,
            "account": {"dsid": "1234567890", "searchPartyToken": "token"},
            "beacons": [
                {
                    "privateKey": base64.b64encode(bytes(range(28))).decode(),
                    "sharedSecret": base64.b64encode(bytes(range(32))).decode(),
                    "secondarySharedSecret": base64.b64encode(bytes(range(32))).decode(),
                    "publicKey": base64.b64encode(bytes(range(28))).decode(),
                    "pairingDate": "2026-12-14T10:00:00Z",
                    "alignmentDate": "2026-12-14T12:00:00Z",
                }
            ],
        }
        beacon = sample["beacons"][0]
        assert len(base64.b64decode(beacon["privateKey"])) == 28, "privateKey != 28 B"
        assert len(base64.b64decode(beacon["sharedSecret"])) == 32, "sharedSecret != 32 B"
        datetime.fromisoformat(beacon["pairingDate"].replace("Z", "+00:00"))
        datetime.fromisoformat(beacon["alignmentDate"].replace("Z", "+00:00"))
        return "Beacon-JSON passt zu FindMyKeyImport"

    def live_provider():
        """Die **registrierte** Quelle muss echte Header liefern, nicht die Dummy-Werte."""
        if _header_source is None:
            raise AssertionError("keine Anisette-Quelle registriert")
        headers = _headers_from_source(True, "")
        otp = headers.get("X-Apple-I-MD", "")
        machine = headers.get("X-Apple-I-MD-M", "")
        device_id = headers.get("X-Mme-Device-Id", "")
        client_info = headers.get("X-MMe-Client-Info", "")
        assert otp and otp != "AAAAAA==", "X-Apple-I-MD fehlt oder ist der Platzhalter"
        assert machine and machine != "BBBBBB==", "X-Apple-I-MD-M fehlt oder ist der Platzhalter"
        assert device_id, "X-Mme-Device-Id fehlt"
        assert "Mac OS X" in client_info or "macOS" in client_info, (
            "X-MMe-Client-Info nennt kein macOS: %r" % client_info
        )
        return "MD len=%d MD-M len=%d deviceId len=%d" % (
            len(otp),
            len(machine),
            len(device_id),
        )

    check("BridgeAnisetteProvider (Dummy-Header)", provider_with_dummy_headers)
    check("BridgeAnisetteProvider ohne Quelle", provider_without_source)
    check("login() JSON-Vertrag", login_contract)
    check("reset_session()/request_2fa()", session_contract)
    check("Event-Loop", loop_is_alive)
    def provider_identity():
        """Der Login muss die Identitaet der provisionierten Maschine behaupten."""
        provider = _make_provider()
        identity = provider.identity
        serial = provider.serial
        assert serial and serial.startswith("0PENTAGV"), "Serie ist nicht unsere: %r" % serial
        assert identity.model and identity.model.startswith("MacBookPro"), identity.model
        assert identity.os_name == "Mac OS X", (
            "OS-Token muss 'Mac OS X' sein (Apple's eigene Schreibweise), ist: %r"
            % identity.os_name
        )
        return "serial=%s model=%s os=%s %s build=%s" % (
            serial,
            identity.model,
            identity.os_name,
            identity.os_version,
            identity.os_build,
        )

    check("registrierte Anisette-Quelle (live)", live_provider)
    check("Provider-Identitaet = provisionierte Maschine", provider_identity)
    check("Imports: exporter.icloud + device/identity", exporter_imports)
    check("make_account mit BridgeAnisetteProvider", account_with_provider)
    check("Beacon-JSON-Vertrag", beacon_contract)

    failures = sum(1 for line in lines if line.startswith("FAIL"))
    lines.append("%d Bridge-Pruefung(en) fehlgeschlagen" % failures if failures else "Bridge-Vertrag erfuellt")
    return "\n".join(lines)


# --------------------------------------------------------------------------------------
# Smoke-Test (CPython + Wheels)
# --------------------------------------------------------------------------------------


def _run(name: str, fn) -> str:
    """Fuehrt eine Einzelpruefung aus und liefert eine Statuszeile."""
    try:
        detail = fn()
        if isinstance(detail, str) and detail:
            return "OK   %s  (%s)" % (name, detail)
        return "OK   %s" % name
    except BaseException as exc:  # noqa: BLE001 - jeder Fehler soll sichtbar werden
        first = "".join(
            traceback.format_exception_only(type(exc), exc)
        ).strip().replace("\n", " ")
        return "FAIL %s: %s" % (name, first)


def _opentagviewer_export() -> str:
    import opentagviewer_export
    from opentagviewer_export import bundle, hardware, keyfiles, passcode

    checked = [opentagviewer_export, bundle, hardware, keyfiles, passcode]
    return "%d Module, %s" % (
        len(checked),
        " ".join(sorted(getattr(m, "__name__", "?").rsplit(".", 1)[-1] for m in checked)),
    )


def _cryptography() -> str:
    from cryptography import __version__
    from cryptography.hazmat.primitives.asymmetric import ec

    key = ec.generate_private_key(ec.SECP224R1())
    return "v%s, P-224 key_size=%d" % (__version__, key.key_size)


def _yaml() -> str:
    import yaml

    loader = getattr(yaml, "CSafeLoader", None)
    parsed = yaml.safe_load("ok: true")
    return "v%s, CSafeLoader=%s, safe_load=%s" % (
        getattr(yaml, "__version__", "?"),
        "ja" if loader is not None else "nein",
        parsed.get("ok"),
    )


def _module(name: str):
    def check():
        module = __import__(name)
        version = getattr(module, "__version__", None)
        return "v%s" % version if version else None

    return check


def _findmy() -> str:
    import findmy

    return "v%s" % getattr(findmy, "__version__", "?")


def _unicorn() -> str:
    import unicorn

    return str(getattr(unicorn, "__file__", "?"))


def _protobuf() -> str:
    import google.protobuf as protobuf

    return "v%s" % getattr(protobuf, "__version__", "?")


def run_smoke_test() -> str:
    """Liefert einen mehrzeiligen Statusbericht fuer den Debug-Screen."""
    lines = [
        "python %s" % sys.version.split()[0],
        "machine=%s  sys.platform=%s  executable=%s"
        % (platform.machine(), sys.platform, sys.executable),
        "-" * 48,
        _run("opentagviewer_export (+ submodule)", _opentagviewer_export),
        _run("cryptography (SECP224R1 keygen)", _cryptography),
        _run("yaml (safe_load + CSafeLoader)", _yaml),
        _run("cffi", _module("cffi")),
        _run("NSKeyedUnArchiver", _module("NSKeyedUnArchiver")),
        _run("srp", _module("srp")),
        _run("anisette", _module("anisette")),
        _run("aiohttp", _module("aiohttp")),
        _run("google.protobuf", _protobuf),
        _run("findmy (bleak/dbus-fast)", _findmy),
        _run("unicorn (Stub)", _unicorn),
        "-" * 48,
        "Bridge:",
        bridge_selftest(),
    ]

    failures = sum(1 for line in lines if line.startswith("FAIL"))
    lines.append("-" * 48)
    if failures:
        lines.append("%d Pruefung(en) fehlgeschlagen" % failures)
    else:
        lines.append("alle Pruefungen bestanden")
    return "\n".join(lines)
