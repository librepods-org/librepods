package me.kavishdevar.librepods.privileged;

// Based on EroNiiChan's Binder interface in #885. Only expose the operations used by LibrePods.
interface ILibrePodsPrivilegedService {
    boolean setMetadata(String address, int key, String value) = 0;
    boolean cameraShutter() = 15;
    // Shizuku's UserService destroy transaction.
    void destroy() = 16777114;
}
