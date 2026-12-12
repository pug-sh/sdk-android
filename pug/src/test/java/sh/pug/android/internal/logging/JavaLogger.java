package sh.pug.android.internal.logging;

import java.util.ArrayList;
import java.util.List;
import sh.pug.android.Logger;

/**
 * A Logger as a Java app writes one, without info. It compiles only while Logger's methods with bodies
 * are Java default methods.
 */
final class JavaLogger implements Logger {
    final List<String> debugs = new ArrayList<>();

    @Override
    public void debug(String message) {
        debugs.add(message);
    }

    @Override
    public void warn(String message, Throwable throwable) {}

    @Override
    public void error(String message, Throwable throwable) {}
}
