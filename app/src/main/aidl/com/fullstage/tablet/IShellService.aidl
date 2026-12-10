package com.fullstage.tablet;

interface IShellService {
    /**
     * Run a shell command with Shizuku's privileged shell UID (2000).
     * Returns stdout + stderr combined, prefixed with "OK:" or "ERR:<exitCode>:".
     */
    String exec(String command);

    /**
     * Cleanly terminates this Shizuku UserService process.
     */
    void destroy() = 16777114;
}
