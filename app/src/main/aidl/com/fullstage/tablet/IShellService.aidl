package com.fullstage.tablet;

interface IShellService {
    /**
     * Cleanly terminates this Shizuku UserService process.
     */
    void destroy() = 16777114;

    /**
     * Run a shell command with Shizuku's privileged shell UID (2000).
     * Returns stdout + stderr combined, prefixed with "OK:" or "ERR:<exitCode>:".
     */
    String exec(String command) = 1;

    /**
     * Calls Android 14+ IPackageManager.setUserMinAspectRatio(packageName, userId, aspectRatio)
     * directly with shell UID 2000 (INSTALL_PACKAGES).
     * aspectRatio values: 0=UNSET, 3=4:3, 4=16:9, 6=FULLSCREEN.
     */
    String setUserMinAspectRatio(String packageName, int aspectRatio) = 2;

    /**
     * Reads current Android 14+ user min aspect ratio for packageName (-1 if unsupported).
     */
    int getUserMinAspectRatio(String packageName) = 3;

    /**
     * Inspects Xiaomi HyperOS `miui_embedding_window` binder methods via reflection.
     */
    String inspectMiuiEmbeddingService() = 4;

    /**
     * Ultra-fast (~1ms) direct IWindowManager binder call to lock display 0 to [rotation]
     * and enable fixed-to-user-rotation, avoiding `sh -c "wm ..."` subprocess overhead.
     */
    String lockRotationFast(int rotation) = 5;

    /**
     * Ultra-fast (~1ms) direct IWindowManager binder call to unlock display 0 back to default.
     */
    String unlockRotationFast() = 6;

    /**
     * Ultra-fast (~1ms) direct IWindowManager binder call to set forced display 0 density.
     */
    String setDensityFast(int density) = 7;

    /**
     * Ultra-fast (~1ms) direct IWindowManager binder call to clear forced display 0 density.
     */
    String clearDensityFast() = 8;
}
