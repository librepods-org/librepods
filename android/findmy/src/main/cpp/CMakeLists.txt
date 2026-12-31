# Native code fuer :findmy - der emulierte Mac (Anisette).
#
# Uebernommen aus OpenTagViewer (app/src/main/cpp/CMakeLists.txt), bewusst ohne dessen
# `adi.cpp`: dort laufen Apples *Android*-ADI-Bibliotheken in-process. Seit 2026-10-12 stellt
# Apple das Find-My-Token (searchPartyToken) nur noch einer Mac-/iPhone-Identitaet aus, eine
# Android-Maschine bekommt es nicht mehr. Deshalb hier ausschliesslich der emulierte Mac.
#
# **Lizenz:** Unicorn ist GPL-2.0 und wird nur in libmacadi.so gelinkt (nie in eine andere
# Bibliothek dieses Projekts). Siehe macadi/NOTICE.md; die Bibliothek laeuft spaeter im
# eigenen Prozess :macadi.

cmake_minimum_required(VERSION 3.22.1)

project("librepods_findmy")

# --------------------------------------------------------------------------------------------
# **Keine Apple-Stubs.**
#
# `llvm-readelf -d libmacadi.so` zeigt nur liblog, libm, libc++_shared, libdl und libc - die
# Stubs libCoreFoundation.so und libmediaplatform.so braucht ausschliesslich Apples
# *libstoreservicescore.so*, also der Android-ADI-Pfad (`adi.cpp`), den dieses Modul bewusst
# nicht portiert. Sie bleiben deshalb draussen: 60 kB pro ABI weniger und die
# libmediaplatform_handwritten.cpp-Falle (SIGBUS durch einen falsch zurueckgegebenen
# C++-Rueckgabewert, OpenTagViewer #232) erst gar nicht im Build.
#
# Die Quelldateien unter stubs/ sind mitkopiert, aber ungenutzt - wer sie spaeter fuer den
# Android-ADI-Pfad braucht, bindet sie hier wieder ein.
# --------------------------------------------------------------------------------------------

# --------------------------------------------------------------------------------------------
# Der emulierte Mac: Apple's macOS-CoreADI unter Unicorn (statisch in macadi_core).
# --------------------------------------------------------------------------------------------

include("${CMAKE_CURRENT_SOURCE_DIR}/macadi/MacAdi.cmake")

# Eigene Bibliothek, nicht Teil von libopentagviewer.so: der Emulator ist GPL-2.0, mehrere MB
# gross und soll nur geladen werden, wenn der emulierte Mac tatsaechlich gebraucht wird.
add_library(macadi SHARED macadi/jni.cpp)

target_compile_options(macadi PRIVATE -fexceptions)

# 16-KB-Seitengroesse: fuer Geraete mit 16-KB-Pages muss das Alignment der LOAD-Segmente
# mitwachsen, sonst scheitert das Laden der Bibliothek.
target_link_options(macadi PRIVATE -Wl,-z,max-page-size=16384)

target_link_libraries(macadi PRIVATE macadi_core log)
