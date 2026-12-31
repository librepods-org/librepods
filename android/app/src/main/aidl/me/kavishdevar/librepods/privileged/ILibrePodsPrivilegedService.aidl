package me.kavishdevar.librepods.privileged;

// Based on EroNiiChan's Binder interface in #885. Only expose the operations used by LibrePods.
interface ILibrePodsPrivilegedService {
    boolean setMetadata(String address, int key, String value) = 0;
    boolean setMediaActive(String address, boolean active) = 1;
    boolean pausePlayer(String address) = 2;
    boolean resumePlayer(String address) = 3;
    boolean requestConnection(String address, boolean connect) = 4;
    String audioStatus(String address) = 5;
    int getControls(String address) = 6;
    boolean setControls(String address, boolean enabled) = 7;
    String recoverHeadset(String address, boolean directLoss) = 10;
    void watchCall(boolean active) = 11;
    // Shizuku's UserService destroy transaction.
    void destroy() = 16777114;
}
