package com.minebridge.logging;

import org.slf4j.ILoggerFactory;
import org.slf4j.IMarkerFactory;
import org.slf4j.Marker;
import org.slf4j.helpers.BasicMDCAdapter;
import org.slf4j.helpers.BasicMarkerFactory;
import org.slf4j.helpers.FormattingTuple;
import org.slf4j.helpers.LegacyAbstractLogger;
import org.slf4j.helpers.MessageFormatter;
import org.slf4j.spi.MDCAdapter;
import org.slf4j.spi.SLF4JServiceProvider;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * SLF4J 2.x service provider bridging relocated JDA/dependency SLF4J logging
 * into MineBridge's Bukkit/Paper {@link Logger} ({@code java.util.logging.Logger}).
 *
 * <p>Avoids any dependency on {@code MineBridgePlugin} static state and safely
 * falls back to {@code Logger.getLogger("MineBridge")} before plugin load or after disable.
 */
public final class MineBridgeSlf4jProvider implements SLF4JServiceProvider {

    public static final String REQUESTED_API_VERSION = "2.0.17";

    private static final Logger FALLBACK_LOGGER = Logger.getLogger("MineBridge");
    private static volatile Logger delegateLogger;

    private ILoggerFactory loggerFactory;
    private IMarkerFactory markerFactory;
    private MDCAdapter mdcAdapter;

    /**
     * Installs the active plugin JUL logger without coupling SLF4J initialization to Bukkit classes.
     */
    public static void setDelegateLogger(Logger logger) {
        if (logger != null) {
            delegateLogger = logger;
        }
    }

    /**
     * Clears the plugin delegate logger on shutdown if it matches {@code expected}.
     */
    public static void clearDelegateLogger(Logger expected) {
        if (expected == null || delegateLogger == expected) {
            delegateLogger = null;
        }
    }

    static Logger resolveDelegateLogger() {
        Logger active = delegateLogger;
        return active != null ? active : FALLBACK_LOGGER;
    }

    @Override
    public ILoggerFactory getLoggerFactory() {
        return loggerFactory;
    }

    @Override
    public IMarkerFactory getMarkerFactory() {
        return markerFactory;
    }

    @Override
    public MDCAdapter getMDCAdapter() {
        return mdcAdapter;
    }

    @Override
    public String getRequestedApiVersion() {
        return REQUESTED_API_VERSION;
    }

    @Override
    public void initialize() {
        loggerFactory = new JulLoggerFactory();
        markerFactory = new BasicMarkerFactory();
        mdcAdapter = new BasicMDCAdapter();
    }

    static final class JulLoggerFactory implements ILoggerFactory {

        private final ConcurrentMap<String, org.slf4j.Logger> loggers = new ConcurrentHashMap<>();

        @Override
        public org.slf4j.Logger getLogger(String name) {
            String key = name != null && !name.isBlank() ? name : "MineBridge";
            return loggers.computeIfAbsent(key, JulLogger::new);
        }
    }

    static final class JulLogger extends LegacyAbstractLogger {

        private static final long serialVersionUID = 1L;
        private static final ThreadLocal<Boolean> LOGGING_ACTIVE = new ThreadLocal<>();

        private final String shortPrefix;

        JulLogger(String name) {
            this.name = name;
            this.shortPrefix = extractShortPrefix(name);
        }

        @Override
        protected String getFullyQualifiedCallerName() {
            return null;
        }

        @Override
        public boolean isTraceEnabled() {
            return resolveDelegateLogger().isLoggable(Level.FINER);
        }

        @Override
        public boolean isDebugEnabled() {
            return resolveDelegateLogger().isLoggable(Level.FINE);
        }

        @Override
        public boolean isInfoEnabled() {
            return resolveDelegateLogger().isLoggable(Level.INFO);
        }

        @Override
        public boolean isWarnEnabled() {
            return resolveDelegateLogger().isLoggable(Level.WARNING);
        }

        @Override
        public boolean isErrorEnabled() {
            return resolveDelegateLogger().isLoggable(Level.SEVERE);
        }

        @Override
        protected void handleNormalizedLoggingCall(
                org.slf4j.event.Level level,
                Marker marker,
                String messagePattern,
                Object[] arguments,
                Throwable throwable) {
            if (Boolean.TRUE.equals(LOGGING_ACTIVE.get())) {
                return;
            }
            Level julLevel = toJulLevel(level);
            Logger target = resolveDelegateLogger();
            if (!target.isLoggable(julLevel)) {
                return;
            }

            LOGGING_ACTIVE.set(Boolean.TRUE);
            try {
                String safePattern = messagePattern != null ? messagePattern : "";
                String formatted;
                Throwable resolvedThrowable = throwable;

                if (arguments != null && arguments.length > 0) {
                    FormattingTuple tuple = MessageFormatter.arrayFormat(safePattern, arguments);
                    formatted = tuple.getMessage() != null ? tuple.getMessage() : "";
                    if (resolvedThrowable == null) {
                        resolvedThrowable = tuple.getThrowable();
                    }
                } else {
                    formatted = safePattern;
                }

                String output = shortPrefix.isEmpty() ? formatted : shortPrefix + formatted;
                if (resolvedThrowable != null) {
                    target.log(julLevel, output, resolvedThrowable);
                } else {
                    target.log(julLevel, output);
                }
            } finally {
                LOGGING_ACTIVE.remove();
            }
        }

        static Level toJulLevel(org.slf4j.event.Level level) {
            if (level == null) {
                return Level.INFO;
            }
            return switch (level) {
                case TRACE -> Level.FINER;
                case DEBUG -> Level.FINE;
                case INFO -> Level.INFO;
                case WARN -> Level.WARNING;
                case ERROR -> Level.SEVERE;
            };
        }

        private static String extractShortPrefix(String loggerName) {
            if (loggerName == null || loggerName.isBlank()) {
                return "";
            }
            String trimmed = loggerName.trim();
            int lastDot = trimmed.lastIndexOf('.');
            String shortName = lastDot >= 0 && lastDot < trimmed.length() - 1
                    ? trimmed.substring(lastDot + 1)
                    : trimmed;
            if (shortName.isBlank() || "MineBridge".equalsIgnoreCase(shortName)) {
                return "";
            }
            return "[" + shortName + "] ";
        }
    }
}
