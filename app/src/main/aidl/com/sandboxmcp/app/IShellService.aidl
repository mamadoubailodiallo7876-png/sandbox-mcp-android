package com.sandboxmcp.app;

import android.view.Surface;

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

    /**
     * Create a privileged PUBLIC/OWN_CONTENT_ONLY VirtualDisplay attached to the given Surface.
     * Returns the created displayId, or -1 on failure.
     */
    int createVirtualDisplay(String name, int width, int height, int dpi, in Surface surface) = 5;

    /**
     * Release the privileged VirtualDisplay if active.
     */
    void releaseVirtualDisplay() = 6;

    /**
     * Dump the visible UI accessibility tree strictly for the given displayId (never display 0).
     * Returns JSON: {"ok":true,"displayId":...,"windowCount":...,"elements":[...]}
     */
    String dumpUiTreeForDisplay(int displayId) = 7;

    /**
     * Create a privileged concurrent session VirtualDisplay without an attached Surface.
     * Returns the created displayId, or -1 on failure.
     */
    int createSessionDisplay(String name, int width, int height, int dpi) = 8;

    /**
     * Release the privileged session VirtualDisplay matching displayId if active.
     */
    void releaseSessionDisplay(int displayId) = 9;

    /**
     * Inject a MotionEvent directly into the given displayId without spawning `input`.
     * Returns true on success, false if unavailable/denied.
     */
    boolean injectMotionEvent(int displayId, int action, float x, float y, long downTimeMs, long eventTimeMs) = 10;

    /**
     * Inject a KeyEvent (DOWN + UP) directly into the given displayId without spawning `input`.
     * Returns true on success, false if unavailable/denied.
     */
    boolean injectKeyEvent(int displayId, int keyCode) = 11;
}
