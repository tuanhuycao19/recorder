package com.wifirecorder.app;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Lời bài hát: văn bản thường, hoặc định dạng LRC có mốc thời gian "[mm:ss.xx] câu hát". */
final class Lyrics {
    static final class Line {
        final long timeMs;      // -1 nếu không có mốc thời gian
        final String text;
        int start;              // vị trí ký tự trong văn bản hiển thị
        int end;

        Line(long timeMs, String text) {
            this.timeMs = timeMs;
            this.text = text;
        }
    }

    private static final Pattern TAG = Pattern.compile("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]");
    private static final Pattern META = Pattern.compile("^\\[[a-zA-Z]+:.*]$");   // [ti:...], [ar:...]

    final List<Line> lines = new ArrayList<>();
    final boolean timed;
    final String display;      // văn bản hiển thị (đã bỏ mốc thời gian)

    private Lyrics(List<Line> ls, boolean timed) {
        this.timed = timed;
        StringBuilder sb = new StringBuilder();
        for (Line l : ls) {
            l.start = sb.length();
            sb.append(l.text);
            l.end = sb.length();
            sb.append('\n');
            lines.add(l);
        }
        if (sb.length() > 0) sb.setLength(sb.length() - 1);
        display = sb.toString();
    }

    static Lyrics parse(String raw) {
        List<Line> timedLines = new ArrayList<>();
        List<Line> plain = new ArrayList<>();
        int timedCount = 0;
        for (String rawLine : raw.replace("\r", "").split("\n", -1)) {
            String s = rawLine.trim();
            if (META.matcher(s).matches() && !TAG.matcher(s).lookingAt()) continue;
            Matcher m = TAG.matcher(s);
            List<Long> times = new ArrayList<>();
            int pos = 0;
            while (m.find() && m.start() == pos) {   // có thể nhiều mốc cho 1 câu: [00:10][00:50]Điệp khúc
                long min = Long.parseLong(m.group(1)), sec = Long.parseLong(m.group(2));
                long frac = 0;
                if (m.group(3) != null) {
                    String f = m.group(3);
                    frac = Long.parseLong(f) * (f.length() == 1 ? 100 : f.length() == 2 ? 10 : 1);
                }
                times.add(min * 60000 + sec * 1000 + frac);
                pos = m.end();
            }
            String text = s.substring(pos).trim();
            if (times.isEmpty()) {
                plain.add(new Line(-1, rawLine.trim()));
            } else {
                timedCount++;
                for (long t : times) timedLines.add(new Line(t, text));
            }
        }
        if (timedCount > 0 && timedCount * 2 >= nonEmpty(plain) + timedCount) {
            timedLines.sort((a, b) -> Long.compare(a.timeMs, b.timeMs));
            return new Lyrics(timedLines, true);
        }
        // văn bản thường: giữ nguyên các dòng (kể cả dòng trống để tách đoạn)
        List<Line> all = new ArrayList<>();
        for (String rawLine : raw.replace("\r", "").split("\n", -1)) all.add(new Line(-1, rawLine.trim()));
        while (!all.isEmpty() && all.get(all.size() - 1).text.isEmpty()) all.remove(all.size() - 1);
        return new Lyrics(all, false);
    }

    private static int nonEmpty(List<Line> ls) {
        int n = 0;
        for (Line l : ls) if (!l.text.isEmpty()) n++;
        return n;
    }

    /** Chỉ số câu đang hát tại thời điểm ms (LRC), -1 nếu chưa tới câu đầu. */
    int indexAt(long ms) {
        if (!timed) return -1;
        int lo = 0, hi = lines.size() - 1, ans = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (lines.get(mid).timeMs <= ms) {
                ans = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return ans;
    }
}
