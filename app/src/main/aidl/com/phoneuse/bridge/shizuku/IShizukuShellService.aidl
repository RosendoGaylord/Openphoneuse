package com.phoneuse.bridge.shizuku;

interface IShizukuShellService {
    /**
     * Reserved transaction code required by Shizuku UserService teardown.
     */
    void destroy() = 16777114;

    /**
     * Executes an allowlisted argv array directly via ProcessBuilder (no sh -c).
     * Returns a compact JSON string with exitCode, stdout (or base64 if binary), stderr, timedOut.
     */
    String execAllowlisted(in String[] argv, long timeoutMs, boolean binaryBase64) = 1;

    /**
     * Immediately destroys any currently running child process.
     */
    void cancelActive() = 2;

    /**
     * Returns the UID of this UserService process (2000 for ADB shell, 0 for root).
     */
    int getUid() = 3;
}
