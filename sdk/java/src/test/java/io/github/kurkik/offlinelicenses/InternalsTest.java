package io.github.kurkik.offlinelicenses;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kurkik.offlinelicenses.internal.Json;
import io.github.kurkik.offlinelicenses.internal.Text;
import java.math.BigDecimal;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class InternalsTest {

    @Test
    void jsonRoundTrip() throws Exception {
        String text = "{\"a\":[1,-2.5,true,false,null,\"x\\\"\\n\\u00e9\\ud83d\\ude00\"],\"b\":{}}";
        Object parsed = Json.parse(" " + text + "\n");
        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("a", java.util.Arrays.asList(1L, new BigDecimal("-2.5"), true, false, null, "x\"\né😀"));
        expected.put("b", Map.of());
        assertEquals(expected, parsed);
        assertEquals(parsed, Json.parse(Json.write(parsed)));
        assertEquals("\"\\u0001\"", Json.write("\u0001"));
    }

    @Test
    void jsonRejects() {
        for (String bad : new String[] {"", "{", "{\"a\"}", "[1,]", "01", "1.", "-", "\"\\x\"", "{} x", "tru", "\"a\nb\"",
                "[1 2]", "{\"a\":1,}", "NaN", "'a'"}) {
            assertThrows(Json.ParseException.class, () -> Json.parse(bad), bad);
        }
        assertNull(Json.parseObject("[]"));
        assertNull(Json.parseObject("nope"));
    }

    @Test
    void jsonDuplicateKeysLastWins() throws Exception {
        assertEquals(Map.of("a", 2L), Json.parse("{\"a\":1,\"a\":2}"));
    }

    @Test
    void safeIntegers() throws Exception {
        assertEquals(1L, Json.safeInteger(Json.parse("1.0")));
        assertEquals(1000L, Json.safeInteger(Json.parse("1e3")));
        assertEquals(0L, Json.safeInteger(Json.parse("-0")));
        assertNull(Json.safeInteger(Json.parse("1.5")));
        assertNull(Json.safeInteger(Json.parse("9007199254740992")));
        assertEquals(9007199254740991L, Json.safeInteger(Json.parse("9007199254740991")));
        assertNull(Json.safeInteger(Json.parse("123456789012345678901234567890")));
        assertNull(Json.safeInteger(Json.parse("1e999999")));
        assertNull(Json.safeInteger("1"));
    }

    @Test
    void trimLikeJavaScript() {
        assertEquals("a b", Text.trim("\u00a0\ufeff\t a b\r\n\u2028\u3000"));
        assertTrue(Text.isBlank(" \n"));
        assertTrue(Text.isBlank(null));
        assertFalse(Text.isBlank(" x "));
    }

    @Test
    void base64UrlLikeNode() {
        byte[] bytes = new byte[64];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (i * 7);
        }
        String s = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        assertArrayEquals(bytes, Text.base64Url(s));
        assertEquals(0, Text.base64Url("A").length, "one leftover character gives no byte");
        assertEquals(63, Text.base64Url(s.substring(0, 85)).length);
        assertFalse(Text.isBase64Url("ab="));
        assertFalse(Text.isBase64Url(""));
        assertTrue(Text.isBase64Url("aZ09-_"));
    }

    @Test
    void utf8() {
        assertEquals("é", Text.utf8(new byte[] {(byte) 0xC3, (byte) 0xA9}));
        assertEquals("x", Text.utf8(new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, 'x'}));
        assertNull(Text.utf8(new byte[] {(byte) 0xFF}));
    }

    @Test
    void sha256() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", Text.sha256Hex(""));
    }

    @Test
    void freeze() {
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) Json.freeze(Map.of("a", List.of(1L)));
        assertThrows(UnsupportedOperationException.class, () -> m.put("b", 1L));
    }
}
