package com.impatient0.envoy.policy;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.SplittableRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Inclusive daily availability window in {@code HH:MM-HH:MM} format (ADR 0004 §3).
 * Supports overnight wrap (e.g. {@code 11:00-01:00}), full 24h ({@code 00:00-23:59}),
 * interval union normalization, and deterministic per-local-day edge jitter.
 */
public record AvailabilityWindow(int startMinute, int endMinute) {

    public static final int MINUTES_PER_DAY = 24 * 60;
    public static final AvailabilityWindow ALWAYS_AVAILABLE = new AvailabilityWindow(0, MINUTES_PER_DAY - 1);

    private static final Pattern SPEC_PATTERN =
            Pattern.compile("^\\s*(\\d{2}):(\\d{2})\\s*-\\s*(\\d{2}):(\\d{2})\\s*$");

    public AvailabilityWindow {
        if (startMinute < 0 || startMinute >= MINUTES_PER_DAY) {
            throw new PolicyValidationException("availability_window start minute out of range: " + startMinute);
        }
        if (endMinute < 0 || endMinute >= MINUTES_PER_DAY) {
            throw new PolicyValidationException("availability_window end minute out of range: " + endMinute);
        }
    }

    public static AvailabilityWindow parse(String spec) {
        if (spec == null || spec.isBlank()) {
            throw new PolicyValidationException("availability_window entry must not be blank");
        }
        Matcher matcher = SPEC_PATTERN.matcher(spec);
        if (!matcher.matches()) {
            throw new PolicyValidationException(
                    "Invalid availability_window '" + spec + "'; expected HH:MM-HH:MM");
        }
        int startHour = Integer.parseInt(matcher.group(1));
        int startMin = Integer.parseInt(matcher.group(2));
        int endHour = Integer.parseInt(matcher.group(3));
        int endMin = Integer.parseInt(matcher.group(4));
        if (startHour > 23 || startMin > 59 || endHour > 23 || endMin > 59) {
            throw new PolicyValidationException(
                    "Invalid time in availability_window '" + spec + "'; hours must be 00-23 and minutes 00-59");
        }
        return new AvailabilityWindow(startHour * 60 + startMin, endHour * 60 + endMin);
    }

    public static List<AvailabilityWindow> parseList(List<String> specs, String path) {
        Objects.requireNonNull(specs, path + " must not be null");
        if (specs.isEmpty()) {
            throw new PolicyValidationException(path + " must not be empty when specified");
        }
        List<AvailabilityWindow> parsed = new ArrayList<>(specs.size());
        for (String spec : specs) {
            parsed.add(parse(spec));
        }
        return union(parsed);
    }

    public boolean isOvernight() {
        return startMinute > endMinute;
    }

    public boolean isAlwaysAvailable() {
        return startMinute == 0 && endMinute == MINUTES_PER_DAY - 1;
    }

    public LocalTime startTime() {
        return LocalTime.of(startMinute / 60, startMinute % 60);
    }

    public LocalTime endTime() {
        return LocalTime.of(endMinute / 60, endMinute % 60);
    }

    public boolean contains(LocalTime time) {
        Objects.requireNonNull(time, "time must not be null");
        int minute = time.getHour() * 60 + time.getMinute();
        if (!isOvernight()) {
            return minute >= startMinute && minute <= endMinute;
        }
        return minute >= startMinute || minute <= endMinute;
    }

    public static boolean contains(Collection<AvailabilityWindow> windows, LocalTime time) {
        Objects.requireNonNull(time, "time must not be null");
        if (windows == null || windows.isEmpty()) {
            return false;
        }
        for (AvailabilityWindow window : windows) {
            if (window.contains(time)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isAlwaysAvailable(Collection<AvailabilityWindow> windows) {
        if (windows == null || windows.isEmpty()) {
            return false;
        }
        List<AvailabilityWindow> normalized = union(windows);
        return normalized.size() == 1 && normalized.getFirst().isAlwaysAvailable();
    }

    /**
     * Computes the sorted interval union of availability windows, splitting overnight ranges at midnight,
     * merging overlapping/adjacent minute intervals, and recombining midnight-spanning tails cleanly.
     */
    public static List<AvailabilityWindow> union(Collection<AvailabilityWindow> windows) {
        if (windows == null || windows.isEmpty()) {
            return List.of();
        }
        List<int[]> segments = new ArrayList<>(windows.size() * 2);
        for (AvailabilityWindow w : windows) {
            Objects.requireNonNull(w, "availability window must not be null");
            if (!w.isOvernight()) {
                segments.add(new int[] {w.startMinute(), w.endMinute()});
            } else {
                segments.add(new int[] {0, w.endMinute()});
                segments.add(new int[] {w.startMinute(), MINUTES_PER_DAY - 1});
            }
        }
        segments.sort(Comparator.comparingInt((int[] s) -> s[0]).thenComparingInt(s -> s[1]));

        List<int[]> merged = new ArrayList<>();
        for (int[] seg : segments) {
            if (merged.isEmpty()) {
                merged.add(seg);
                continue;
            }
            int[] tail = merged.getLast();
            if (seg[0] <= tail[1] + 1) {
                tail[1] = Math.max(tail[1], seg[1]);
            } else {
                merged.add(seg);
            }
        }

        if (merged.size() >= 2
                && merged.getFirst()[0] == 0
                && merged.getLast()[1] == MINUTES_PER_DAY - 1) {
            int[] head = merged.removeFirst();
            int[] tail = merged.removeLast();
            List<AvailabilityWindow> result = new ArrayList<>(merged.size() + 1);
            for (int[] seg : merged) {
                result.add(new AvailabilityWindow(seg[0], seg[1]));
            }
            result.add(new AvailabilityWindow(tail[0], head[1]));
            result.sort(Comparator.comparingInt(AvailabilityWindow::startMinute));
            return List.copyOf(result);
        }

        return merged.stream()
                .map(seg -> new AvailabilityWindow(seg[0], seg[1]))
                .toList();
    }

    /**
     * Applies deterministic per-{@code (chatId, localDate)} edge jitter in {@code [-maxJitter, +maxJitter]}.
     * Skipped when the resolved availability already covers full 24h ({@code 00:00-23:59}) or jitter is zero.
     */
    public static List<AvailabilityWindow> applyDailyJitter(
            List<AvailabilityWindow> baseWindows,
            long chatId,
            LocalDate localDate,
            Duration maxJitter) {
        Objects.requireNonNull(baseWindows, "baseWindows must not be null");
        Objects.requireNonNull(localDate, "localDate must not be null");
        if (baseWindows.isEmpty()
                || maxJitter == null
                || maxJitter.isZero()
                || maxJitter.isNegative()
                || isAlwaysAvailable(baseWindows)) {
            return baseWindows;
        }
        int jitterMin = (int) Math.min(720L, maxJitter.toMinutes());
        if (jitterMin <= 0) {
            return baseWindows;
        }

        long seed = mix64(chatId ^ mix64(localDate.toEpochDay()));
        SplittableRandom rng = new SplittableRandom(seed);
        List<AvailabilityWindow> shifted = new ArrayList<>(baseWindows.size());
        for (AvailabilityWindow w : baseWindows) {
            int dStart = rng.nextInt(-jitterMin, jitterMin + 1);
            int dEnd = rng.nextInt(-jitterMin, jitterMin + 1);
            if (!w.isOvernight()) {
                int ns = Math.clamp(w.startMinute() + dStart, 0, MINUTES_PER_DAY - 1);
                int ne = Math.clamp(w.endMinute() + dEnd, 0, MINUTES_PER_DAY - 1);
                if (ns > ne) {
                    ne = ns;
                }
                shifted.add(new AvailabilityWindow(ns, ne));
            } else {
                int ns = Math.floorMod(w.startMinute() + dStart, MINUTES_PER_DAY);
                int ne = Math.floorMod(w.endMinute() + dEnd, MINUTES_PER_DAY);
                if (ns <= ne) {
                    // Prevent extreme jitter on a narrow overnight window from wrapping into a whole-day span.
                    ne = ns;
                }
                shifted.add(new AvailabilityWindow(ns, ne));
            }
        }
        return union(shifted);
    }

    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }

    @Override
    public String toString() {
        return "%02d:%02d-%02d:%02d"
                .formatted(startMinute / 60, startMinute % 60, endMinute / 60, endMinute % 60);
    }
}
