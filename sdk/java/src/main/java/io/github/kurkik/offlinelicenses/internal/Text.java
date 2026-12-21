package io.github.kurkik.offlinelicenses.internal;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Text helpers that behave like the JavaScript reference, so every SDK agrees. Not part of the API. */
public final class Text {
    private Text() {
    }

    /**
     * Removes surrounding whitespace the way JavaScript's {@code String.prototype.trim} does (including no-break
     * space, BOM and line separators).
     *
     * @param s the text
     * @return the trimmed text
     */
    public static String trim(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && isWhitespace(s.charAt(start))) {
            start++;
        }
        while (end > start && isWhitespace(s.charAt(end - 1))) {
            end--;
        }
        return s.substring(start, end);
    }

    /**
     * Whether a value is absent: {@code null} or only whitespace.
     *
     * @param s the value
     * @return true if it is blank
     */
    public static boolean isBlank(String s) {
        return s == null || trim(s).isEmpty();
    }

    private static boolean isWhitespace(char c) {
        switch (c) {
            case '\t':
            case '\n':
            case 0x0B:
            case '\f':
            case '\r':
            case ' ':
            case 0xA0:
            case 0xFEFF:
            case 0x2028:
            case 0x2029:
                return true;
            default:
                return Character.getType(c) == Character.SPACE_SEPARATOR;
        }
    }

    /**
     * Decodes strict UTF-8, dropping one leading byte order mark (as {@code TextDecoder} does).
     *
     * @param bytes the bytes
     * @return the text, or {@code null} if the bytes are not valid UTF-8
     */
    public static String utf8(byte[] bytes) {
        try {
            String s = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            return s.startsWith("\uFEFF") ? s.substring(1) : s;
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /**
     * Lowercase hex SHA-256 of the UTF-8 bytes of a text.
     *
     * @param s the text
     * @return 64 hex digits
     */
    public static String sha256Hex(String s) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every Java platform", e);
        }
    }

    /**
     * Whether a part is non-empty unpadded base64url: {@code [A-Za-z0-9_-]+}.
     *
     * @param part the text
     * @return true if it is
     */
    public static boolean isBase64Url(String part) {
        if (part.isEmpty()) {
            return false;
        }
        for (int i = 0; i < part.length(); i++) {
            if (value(part.charAt(i)) < 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * Decodes unpadded base64url like Node's {@code Buffer.from(s, "base64url")}: leftover bits are dropped and a
     * single trailing character yields no byte. Call {@link #isBase64Url} first.
     *
     * @param part base64url text
     * @return the bytes
     */
    public static byte[] base64Url(String part) {
        byte[] out = new byte[part.length() * 3 / 4];
        int n = 0;
        int buffer = 0;
        int bits = 0;
        for (int i = 0; i < part.length(); i++) {
            buffer = (buffer << 6) | value(part.charAt(i));
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out[n++] = (byte) (buffer >> bits);
                buffer &= (1 << bits) - 1;
            }
        }
        return n == out.length ? out : java.util.Arrays.copyOf(out, n);
    }

    private static int value(char c) {
        if (c >= 'A' && c <= 'Z') {
            return c - 'A';
        }
        if (c >= 'a' && c <= 'z') {
            return c - 'a' + 26;
        }
        if (c >= '0' && c <= '9') {
            return c - '0' + 52;
        }
        if (c == '-') {
            return 62;
        }
        if (c == '_') {
            return 63;
        }
        return -1;
    }
}
