package com.minebridge.core.command.component;

import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Encodes and decodes extension-namespaced Discord {@code custom_id} values using the wire
 * format {@code mb:<extensionId>:<localId>} within Discord's 100-character limit.
 */
public final class ComponentWireIdCodec {

    public static final String NAMESPACE_PREFIX = "mb:";
    public static final int MAX_WIRE_CUSTOM_ID_LENGTH = 100;
    private static final Pattern EXTENSION_ID_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");

    public record ParsedWireId(String extensionId, String localId) {
    }

    private ComponentWireIdCodec() {
    }

    /**
     * Validates and encodes {@code mb:<extensionId>:<localId>} ensuring the combined wire ID
     * does not exceed {@value #MAX_WIRE_CUSTOM_ID_LENGTH} characters.
     */
    public static String encode(String extensionId, String localId) {
        validateExtensionId(extensionId);
        validateLocalId(localId);
        String wireId = NAMESPACE_PREFIX + extensionId + ":" + localId;
        if (wireId.length() > MAX_WIRE_CUSTOM_ID_LENGTH) {
            throw new IllegalArgumentException(
                    "Encoded custom_id length (" + wireId.length() + ") exceeds Discord's "
                            + MAX_WIRE_CUSTOM_ID_LENGTH + "-character limit for extension '" + extensionId + "'");
        }
        return wireId;
    }

    /**
     * Validates that a route pattern can fit within Discord's 100-character wire limit when
     * combined with {@code mb:<extensionId>:}.
     */
    public static void validateRoutePatternForExtension(String extensionId, String routePattern) {
        encode(extensionId, routePattern);
    }

    /**
     * Parses a raw Discord {@code custom_id} into {@link ParsedWireId}, returning empty if the
     * ID is null, malformed, or does not belong to the {@code mb:} namespace.
     */
    public static Optional<ParsedWireId> parse(String wireCustomId) {
        if (wireCustomId == null
                || wireCustomId.length() > MAX_WIRE_CUSTOM_ID_LENGTH
                || !wireCustomId.startsWith(NAMESPACE_PREFIX)) {
            return Optional.empty();
        }
        int secondColon = wireCustomId.indexOf(':', NAMESPACE_PREFIX.length());
        if (secondColon <= NAMESPACE_PREFIX.length() || secondColon >= wireCustomId.length() - 1) {
            return Optional.empty();
        }
        String extensionId = wireCustomId.substring(NAMESPACE_PREFIX.length(), secondColon);
        String localId = wireCustomId.substring(secondColon + 1);
        if (!EXTENSION_ID_PATTERN.matcher(extensionId).matches() || !isValidLocalId(localId)) {
            return Optional.empty();
        }
        return Optional.of(new ParsedWireId(extensionId, localId));
    }

    private static void validateExtensionId(String extensionId) {
        Objects.requireNonNull(extensionId, "extensionId must not be null");
        if (!EXTENSION_ID_PATTERN.matcher(extensionId).matches()) {
            throw new IllegalArgumentException("Invalid extensionId: '" + extensionId + "'");
        }
    }

    private static void validateLocalId(String localId) {
        Objects.requireNonNull(localId, "localId must not be null");
        if (!isValidLocalId(localId)) {
            throw new IllegalArgumentException("Invalid extension-local component ID: '" + localId + "'");
        }
    }

    private static boolean isValidLocalId(String localId) {
        if (localId.isBlank() || !localId.equals(localId.trim()) || localId.startsWith(NAMESPACE_PREFIX)) {
            return false;
        }
        for (int i = 0; i < localId.length(); ) {
            int cp = localId.codePointAt(i);
            if (Character.isISOControl(cp)) {
                return false;
            }
            i += Character.charCount(cp);
        }
        return true;
    }
}
