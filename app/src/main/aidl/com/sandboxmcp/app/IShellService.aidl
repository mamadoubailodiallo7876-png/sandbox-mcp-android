package com.sandboxmcp.app;

interface IShellService {
    /**
     * Required by Shizuku UserService to terminate the privileged process cleanly.
     */
    void destroy() = 16777114;

    /**
     * Execute a shell command inside Shizuku's privileged shell process.
     * Returns JSON string: {"exitCode":0,"stdout":"...","stderr":"..."}
     */
    String exec(String command) = 1;

    /**
     * Read a file inside the privileged process as UTF-8 text (truncated if maxBytes > 0).
     */
    String readTextFile(String path, int maxBytes) = 2;

    /**
     * Read a slice of a binary file encoded in Base64 (safe for Binder transaction limits).
     */
    String readFileBase64Chunk(String path, long offset, int length) = 3;

    /**
     * Return file size in bytes, or -1 if missing.
     */
    long getFileSize(String path) = 4;
}
