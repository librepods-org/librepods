package org.librepods.updates;
public final class ApkProvider extends androidx.core.content.FileProvider {
    public boolean onCreate() {
        boolean result = super.onCreate();
        if (!Packages.watch(getContext())) CheckJob.schedule(getContext());
        return result;
    }
}
