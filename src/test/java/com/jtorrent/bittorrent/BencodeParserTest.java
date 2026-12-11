package com.jtorrent.bittorrent;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BencodeParserTest {

    private static Object parse(String s) {
        return new BencodeParser(s.getBytes(StandardCharsets.ISO_8859_1)).parse();
    }

    private static String str(Object o) {
        return new String((byte[]) o, StandardCharsets.UTF_8);
    }

    @Test
    void parsesPrimitives() {
        assertEquals("spam", str(parse("4:spam")));
        assertEquals("", str(parse("0:")));
        assertEquals(42L, parse("i42e"));
        assertEquals(-7L, parse("i-7e"));
        assertEquals(0L, parse("i0e"));
        assertEquals(9_000_000_000L, parse("i9000000000e"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void parsesListsAndDictionaries() {
        List<Object> list = (List<Object>) parse("l4:spami3ee");
        assertEquals("spam", str(list.get(0)));
        assertEquals(3L, list.get(1));

        Map<String, Object> dict = (Map<String, Object>) parse("d3:cow3:moo4:spaml1:a1:bee");
        assertEquals("moo", str(dict.get("cow")));
        assertEquals(2, ((List<Object>) dict.get("spam")).size());
    }

    @Test
    void capturesRawTopLevelInfoBytes() {
        String info = "d6:lengthi10e4:name1:xe";
        BencodeParser parser = new BencodeParser(("d8:announce3:url4:info" + info + "e")
                .getBytes(StandardCharsets.ISO_8859_1));
        parser.parse();
        assertEquals(info, new String(parser.getInfoBytes(), StandardCharsets.ISO_8859_1));
    }

    @Test
    void ignoresNestedInfoKeys() {
        BencodeParser parser = new BencodeParser("d5:outerd4:infoi1eee".getBytes(StandardCharsets.ISO_8859_1));
        parser.parse();
        assertNull(parser.getInfoBytes());
    }

    @Test
    void preservesBinaryStrings() {
        byte[] input = {'3', ':', (byte) 0xFF, 0x00, (byte) 0x80};
        assertArrayEquals(new byte[]{(byte) 0xFF, 0x00, (byte) 0x80}, (byte[]) new BencodeParser(input).parse());
    }

    @Test
    void rejectsMalformedInput() {
        for (String bad : List.of("5:abc", "4spam", "i12", "ie", "i03e", "i-0e", "l4:spam",
                "d3:keye", "di1ei2ee", "x", "-1:a", "99999999999999999999:a")) {
            assertThrows(IllegalArgumentException.class, () -> parse(bad), "should reject: " + bad);
        }
    }

    @Test
    void rejectsExcessiveNesting() {
        String deep = "l".repeat(10_000) + "e".repeat(10_000);
        assertThrows(IllegalArgumentException.class, () -> parse(deep));
    }
}
