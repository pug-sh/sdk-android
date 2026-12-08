package sh.pug.android

/**
 * Receives the SDK's diagnostics in place of Logcat. Calls may arrive on any thread; a logger that
 * throws is contained. Debug messages arrive only when [Options.Builder.debug] is on; [info] arrives
 * either way.
 */
public interface Logger {
    public fun debug(message: String)

    /**
     * Something worth knowing that needs no action, such as the server catching up with events the SDK
     * held for it. Unless overridden, it goes to [debug], with debug logging on or off.
     */
    public fun info(message: String) {
        debug(message)
    }

    public fun warn(message: String, throwable: Throwable?)

    public fun error(message: String, throwable: Throwable?)
}
