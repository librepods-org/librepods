"""Stub-Paket fuer `dbus-fast` auf Android.

`bleak` deklariert `dbus-fast>=1.83.0; sys_platform == "linux"`. Android meldet sich als
Linux, also versucht pip die Abhaengigkeit aufzuloesen - im Chaquopy-Repo liegen aber nur
Wheels bis 1.17.0, und fuer 1.83.0 gibt es keine.

Auf Android nutzt bleak den eigenen Android-Backend-Pfad und importiert `dbus_fast` nie.
Dieses Paket existiert nur, damit die Abhaengigkeitsaufloesung durchlaeuft. Wird es doch
einmal importiert, soll das laut und deutlich scheitern statt still Unsinn zu tun.
"""

raise ImportError(
    "dbus_fast ist auf Android nicht verfuegbar (Stub-Paket). "
    "bleak verwendet hier den Android-Backend-Pfad ohne D-Bus."
)
