package com.minebridge.logging;

import net.dv8tion.jda.internal.utils.JDALogger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.ILoggerFactory;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.SLF4JServiceProvider;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MineBridgeSlf4jProviderTest {

    private Logger testJulLogger;
    private RecordingHandler handler;

    @BeforeEach
    void setUp() {
        MineBridgeSlf4jProvider.clearDelegateLogger(null);
        handler = new RecordingHandler();
        testJulLogger = Logger.getAnonymousLogger();
        testJulLogger.setUseParentHandlers(false);
        testJulLogger.setLevel(Level.INFO);
        testJulLogger.addHandler(handler);
        MineBridgeSlf4jProvider.setDelegateLogger(testJulLogger);
    }

    @AfterEach
    void tearDown() {
        MineBridgeSlf4jProvider.clearDelegateLogger(null);
        if (testJulLogger != null && handler != null) {
            testJulLogger.removeHandler(handler);
        }
    }

    @Test
    void serviceLoaderDiscoversMineBridgeSlf4jProvider() {
        List<SLF4JServiceProvider> providers = new ArrayList<>();
        ServiceLoader.load(SLF4JServiceProvider.class).forEach(providers::add);

        assertTrue(
                providers.stream().anyMatch(MineBridgeSlf4jProvider.class::isInstance),
                "ServiceLoader must discover MineBridgeSlf4jProvider");
    }

    @Test
    void loggerFactoryCreationAndCaching() {
        org.slf4j.Logger first = LoggerFactory.getLogger("net.dv8tion.jda.WebSocketClient");
        org.slf4j.Logger second = LoggerFactory.getLogger("net.dv8tion.jda.WebSocketClient");
        org.slf4j.Logger blank = LoggerFactory.getLogger("   ");

        assertNotNull(first);
        assertSame(first, second);
        assertInstanceOf(MineBridgeSlf4jProvider.JulLogger.class, first);
        assertInstanceOf(MineBridgeSlf4jProvider.JulLogger.class, blank);

        ILoggerFactory factory = LoggerFactory.getILoggerFactory();
        assertInstanceOf(MineBridgeSlf4jProvider.JulLoggerFactory.class, factory);
    }

    @Test
    void traceAndDebugRespectJulLevels() {
        org.slf4j.Logger slf4j = LoggerFactory.getLogger("com.example.WebSocketClient");

        testJulLogger.setLevel(Level.INFO);
        assertFalse(slf4j.isTraceEnabled());
        assertFalse(slf4j.isDebugEnabled());
        slf4j.trace("hidden trace");
        slf4j.debug("hidden debug");
        assertTrue(handler.records.isEmpty());

        testJulLogger.setLevel(Level.FINEST);
        assertTrue(slf4j.isTraceEnabled());
        assertTrue(slf4j.isDebugEnabled());
        slf4j.trace("visible trace");
        slf4j.debug("visible debug");

        assertEquals(2, handler.records.size());
        assertEquals(Level.FINER, handler.records.get(0).getLevel());
        assertEquals("[WebSocketClient] visible trace", handler.records.get(0).getMessage());
        assertEquals(Level.FINE, handler.records.get(1).getLevel());
        assertEquals("[WebSocketClient] visible debug", handler.records.get(1).getMessage());
    }

    @Test
    void infoWarnAndErrorForwardWithPlaceholderFormattingAndThrowables() {
        org.slf4j.Logger slf4j = LoggerFactory.getLogger("net.dv8tion.jda.RestAction");
        IllegalStateException failure = new IllegalStateException("rate limited");

        slf4j.info("Connected shard {} to guild {}", 0, "SurvivalSMP");
        slf4j.warn("Retry attempt {} of {}", 2, 3);
        slf4j.error("Failed request for channel {}", "123456", failure);

        assertEquals(3, handler.records.size());

        assertEquals(Level.INFO, handler.records.get(0).getLevel());
        assertEquals("[RestAction] Connected shard 0 to guild SurvivalSMP",
                handler.records.get(0).getMessage());
        assertNull(handler.records.get(0).getThrown());

        assertEquals(Level.WARNING, handler.records.get(1).getLevel());
        assertEquals("[RestAction] Retry attempt 2 of 3", handler.records.get(1).getMessage());

        assertEquals(Level.SEVERE, handler.records.get(2).getLevel());
        assertEquals("[RestAction] Failed request for channel 123456",
                handler.records.get(2).getMessage());
        assertSame(failure, handler.records.get(2).getThrown());
    }

    @Test
    void handlesNullEdgeCasesAndPreventsRecursion() {
        org.slf4j.Logger slf4j = LoggerFactory.getLogger("MineBridge");

        slf4j.info((String) null);
        slf4j.warn(null, (Object) null);
        slf4j.error((String) null, (Throwable) null);

        assertEquals(3, handler.records.size());
        assertEquals("", handler.records.get(0).getMessage());
        assertEquals("", handler.records.get(1).getMessage());
        assertEquals("", handler.records.get(2).getMessage());

        // Recursive logging inside a JUL handler must not StackOverflow
        handler.clear();
        Handler recursiveHandler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                slf4j.warn("recursive-entry");
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        testJulLogger.addHandler(recursiveHandler);
        try {
            slf4j.info("outer-entry");
        } finally {
            testJulLogger.removeHandler(recursiveHandler);
        }
        assertEquals(1, handler.records.size());
        assertEquals("outer-entry", handler.records.get(0).getMessage());
    }

    @Test
    void fallsBackSafelyWhenPluginDelegateIsCleared() {
        MineBridgeSlf4jProvider.clearDelegateLogger(null);
        Logger fallback = MineBridgeSlf4jProvider.resolveDelegateLogger();
        assertNotNull(fallback);
        assertEquals("MineBridge", fallback.getName());

        RecordingHandler fallbackHandler = new RecordingHandler();
        boolean previousParent = fallback.getUseParentHandlers();
        fallback.setUseParentHandlers(false);
        fallback.addHandler(fallbackHandler);
        try {
            LoggerFactory.getLogger("net.dv8tion.jda.JDA").info("fallback test {}", 42);
            assertEquals(1, fallbackHandler.records.size());
            assertEquals("[JDA] fallback test 42", fallbackHandler.records.get(0).getMessage());
        } finally {
            fallback.removeHandler(fallbackHandler);
            fallback.setUseParentHandlers(previousParent);
        }
    }

    @Test
    void jdaDetectsSlf4jAndProviderNeverWritesToSystemErr() {
        PrintStream originalErr = System.err;
        ByteArrayOutputStream capturedErr = new ByteArrayOutputStream();
        System.setErr(new PrintStream(capturedErr, true, StandardCharsets.UTF_8));
        try {
            assertTrue(JDALogger.SLF4J_ENABLED,
                    "JDA must detect SLF4J instead of falling back to FallbackLogger");

            org.slf4j.Logger jdaLog = JDALogger.getLog("WebSocketClient");
            assertInstanceOf(MineBridgeSlf4jProvider.JulLogger.class, jdaLog);
            jdaLog.warn("Gateway test warning", new RuntimeException("boom"));
        } finally {
            System.setErr(originalErr);
        }

        String stderrText = capturedErr.toString(StandardCharsets.UTF_8);
        assertEquals("", stderrText, "SLF4J/JDA logging must not write directly to System.err");
        assertEquals(1, handler.records.size());
        assertEquals("[WebSocketClient] Gateway test warning", handler.records.get(0).getMessage());
    }

    private static final class RecordingHandler extends Handler {
        private final List<LogRecord> records = new ArrayList<>();

        @Override
        public void publish(LogRecord record) {
            if (record != null) {
                records.add(record);
            }
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}

        void clear() {
            records.clear();
        }
    }
}
