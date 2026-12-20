package dev.surfloader.manager.patcher;

/** User-facing failure raised by the AXML/manifest/APK patcher. */
public class PatchException extends Exception {
    public PatchException(String message) {
        super(message);
    }

    public PatchException(String message, Throwable cause) {
        super(message, cause);
    }
}
