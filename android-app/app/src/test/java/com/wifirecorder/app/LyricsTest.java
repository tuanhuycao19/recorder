package com.wifirecorder.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class LyricsTest {
    @Test
    public void parsesLrcWithMetaAndMultipleTags() {
        Lyrics l = Lyrics.parse("[ti:Bài hát]\n[ar:Ca sĩ]\n[00:05.50] Câu một\n[00:10.2]Câu hai\n"
                + "[00:20.00][01:05.00] Điệp khúc\n\n[00:15.123] Câu ba\n");
        assertTrue(l.timed);
        assertEquals(5, l.lines.size());
        assertEquals(5500, l.lines.get(0).timeMs);
        assertEquals("Câu hai", l.lines.get(1).text);
        assertEquals(10200, l.lines.get(1).timeMs);
        assertEquals(15123, l.lines.get(2).timeMs);       // đã sắp xếp theo thời gian
        assertEquals("Điệp khúc", l.lines.get(3).text);
        assertEquals(65000, l.lines.get(4).timeMs);
        assertEquals(-1, l.indexAt(1000));
        assertEquals(0, l.indexAt(5500));
        assertEquals(2, l.indexAt(19999));
        assertEquals(4, l.indexAt(999999));
        Lyrics.Line line = l.lines.get(1);
        assertEquals("Câu hai", l.display.substring(line.start, line.end));
        assertFalse(l.display.contains("["));
    }

    @Test
    public void plainTextKeepsParagraphs() {
        Lyrics l = Lyrics.parse("Dòng một\nDòng hai\n\nĐoạn hai\n\n");
        assertFalse(l.timed);
        assertEquals("Dòng một\nDòng hai\n\nĐoạn hai", l.display);
        assertEquals(-1, l.indexAt(5000));
        assertEquals("", Lyrics.parse("").display);
    }

    @Test
    public void mostlyPlainTextWithOneBracketIsPlain() {
        Lyrics l = Lyrics.parse("Verse 1\nCâu a\nCâu b\nCâu c\n[00:10] lạc vào");
        assertFalse(l.timed);
    }
}
