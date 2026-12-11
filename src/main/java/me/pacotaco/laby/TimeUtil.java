package me.pacotaco.laby;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class TimeUtil {

    public static final Instant PERMANENT_EXPIRY = Instant.parse("3000-01-01T00:00:00Z");

    private static final Pattern FULL_PATTERN = Pattern.compile("^(\\d+(s|mo|m|h|d|w|y))+$");
    private static final Pattern PART_PATTERN = Pattern.compile("(\\d+)(s|mo|m|h|d|w|y)");
    private static final DateTimeFormatter ISO_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z");

    private TimeUtil() {}

    public static boolean isPermanent(Instant expiry) {
        return !expiry.isBefore(PERMANENT_EXPIRY);
    }

    static Instant parseExpiry(String input, Instant now) {
        if (input == null || input.isEmpty()) {
            return null;
        }
        String lower = input.toLowerCase();
        if (!FULL_PATTERN.matcher(lower).matches()) {
            return null;
        }

        Matcher matcher = PART_PATTERN.matcher(lower);
        ZonedDateTime result = now.atZone(ZoneOffset.UTC);
        while (matcher.find()) {
            long value;
            try {
                value = Long.parseLong(matcher.group(1));
            } catch (NumberFormatException e) {
                return null;
            }
            try {
                result = switch (matcher.group(2)) {
                    case "s"  -> result.plusSeconds(value);
                    case "m"  -> result.plusMinutes(value);
                    case "h"  -> result.plusHours(value);
                    case "d"  -> result.plusDays(value);
                    case "w"  -> result.plusWeeks(value);
                    case "mo" -> result.plusMonths(value);
                    case "y"  -> result.plusYears(value);
                    default   -> result;
                };
            } catch (ArithmeticException | DateTimeException e) {
                return null;
            }
        }

        Instant expiry = result.toInstant();
        return expiry.isAfter(now) ? expiry : null;
    }

    public static String formatDuration(Instant from, Instant to) {
        Duration d = Duration.between(from, to);
        if (d.isNegative() || d.isZero()) {
            return "0s";
        }
        long days = d.toDays();
        long hours = d.toHoursPart();
        long minutes = d.toMinutesPart();
        long seconds = d.toSecondsPart();

        StringBuilder sb = new StringBuilder();
        if (days > 0) sb.append(days).append("d ");
        if (hours > 0) sb.append(hours).append("h ");
        if (minutes > 0) sb.append(minutes).append("m");
        String formatted = sb.toString().trim();
        return formatted.isEmpty() ? seconds + "s" : formatted;
    }

    public static String formatTimestamp(Instant instant, ZoneId zone) {
        return ISO_FORMAT.withZone(zone).format(instant);
    }
}
