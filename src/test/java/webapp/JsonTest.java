package webapp;

import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class JsonTest {
    @Test void roundTrip() {
        String json = "{\"a\":[1,2.5,true,null,\"\\u00e9\\n\\\"\"],\"b\":{},\"big\":123456789012345678901234567890}";
        Object v = Json.parse(json);
        assertEquals(List.of(1L, 2.5, true), ((List<?>) ((Map<?, ?>) v).get("a")).subList(0, 3));
        assertEquals("é\n\"", ((List<?>) ((Map<?, ?>) v).get("a")).get(4));
        assertEquals(json.replace("\\u00e9", "\u00e9"), Json.stringify(v)); // non-ASCII is written as-is
    }

    @Test void stringifyTypes() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("n", null); m.put("arr", new int[]{1, 2}); m.put("nan", Double.NaN); m.put("ctl", "\u0001");
        assertEquals("{\"n\":null,\"arr\":[1,2],\"nan\":null,\"ctl\":\"\\u0001\"}", Json.stringify(m));
    }

    @Test void rejectsMalformed() {
        for (String bad : new String[]{"", "[1,]", "{\"a\" 1}", "01", "\"\\x\"", "[1] 2", "tru", "-", "\"\\u12G4\""})
            assertThrows(Json.JsonException.class, () -> Json.parse(bad), bad);
        assertThrows(Json.JsonException.class, () -> Json.parseObject("[1]"));
    }

    @Test void deepNestingIsRejectedNotStackOverflow() {
        assertThrows(Json.JsonException.class, () -> Json.parse("[".repeat(200_000)));
        assertEquals(1, ((List<?>) Json.parse("[".repeat(500) + "1" + "]".repeat(500))).size()); // reasonable depth still fine
    }

    @Test void cyclicStructureIsRejected() {
        List<Object> self = new ArrayList<>();
        self.add(self);
        assertThrows(IllegalArgumentException.class, () -> Json.stringify(self));
    }
}
