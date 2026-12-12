package com.zyacodes.olstar.utils;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.Locale;

/** The inspection windows and cutoff times are always in Philippine time. */
public final class VehicleInspectionPolicy {
    public static final ZoneId ZONE = ZoneId.of("Asia/Manila");
    public static final String[] SIDES = {"front", "back", "left", "right", "inside"};
    public static final int PHOTO_COUNT = 14;
    public static final int VIDEO_INDEX = PHOTO_COUNT;
    public static final int MEDIA_COUNT = PHOTO_COUNT + 1;

    public static int sideIndex(int index) {
        if (index < 0 || index >= PHOTO_COUNT) throw new IllegalArgumentException("Invalid photo slot");
        if (index < 2) return 0;
        if (index < 4) return 1;
        if (index < 8) return 2;
        if (index < 12) return 3;
        return 4;
    }

    public static String photoKey(int index) {
        int[] starts = {0, 2, 4, 8, 12};
        return "photo" + (index - starts[sideIndex(index)] + 1);
    }

    public static boolean areMediaOnTime(Window window, long[] times, long checkedAt) {
        if (times == null || times.length != MEDIA_COUNT) return false;
        for (long time : times) if (!window.contains(time) || time > checkedAt) return false;
        return true;
    }
    // These times end BOTH the qualifying-trip window and the photo-taking window.
    // Adjust the testing hours below as needed. Set these to 3 and 15 for production.
    public static final LocalTime MORNING_CUTOFF = LocalTime.of(8, 0);
    public static final LocalTime AFTERNOON_CUTOFF = LocalTime.of(15, 0);

    private VehicleInspectionPolicy() {}

    public static String inspectionPath(Window window, String vehicleKey, String uid) {
        return "vehicleInspections/" + window.date + "/" + window.period + "/" + vehicleKey + "/" + uid;
    }

    public static Window windowFor(String date, String time) {
        return windowFor(date, time, MORNING_CUTOFF, AFTERNOON_CUTOFF);
    }

    static Window windowFor(String date, String time, LocalTime morningCutoff, LocalTime afternoonCutoff) {
        LocalDate day = LocalDate.parse(date);
        LocalTime departure = parseTime(time);
        boolean morning = departure.isBefore(LocalTime.NOON);
        long start = day.atTime(morning ? LocalTime.MIDNIGHT : LocalTime.NOON)
                .atZone(ZONE).toInstant().toEpochMilli();
        long end = day.atTime(morning ? morningCutoff : afternoonCutoff)
                .atZone(ZONE).toInstant().toEpochMilli();
        return new Window(day.toString(), morning ? "AM" : "PM", start, end);
    }

    public static LocalTime parseTime(String value) {
        if (value == null) throw new IllegalArgumentException("Missing trip time");
        String time = value.trim().toUpperCase(Locale.US).replaceAll("\\s+", "");
        if (time.equals("12NOON") || time.equals("12NN")) return LocalTime.NOON;
        if (time.equals("12MIDNIGHT") || time.equals("12MN")) return LocalTime.MIDNIGHT;
        for (String pattern : new String[]{"h:mma", "ha", "H:mm", "H:mm:ss"}) {
            try {
                return LocalTime.parse(time, DateTimeFormatter.ofPattern(pattern, Locale.US)
                        .withResolverStyle(ResolverStyle.STRICT));
            } catch (java.time.format.DateTimeParseException ignored) {
                // Existing schedules contain both 12-hour and 24-hour times.
            }
        }
        throw new IllegalArgumentException("Invalid trip time: " + value);
    }

    public static boolean isWithinPhotoCutoff(String time) {
        return isWithinPhotoCutoff(time, MORNING_CUTOFF, AFTERNOON_CUTOFF);
    }

    static boolean isWithinPhotoCutoff(String time, LocalTime morningCutoff, LocalTime afternoonCutoff) {
        LocalTime departure = parseTime(time);
        return !departure.isAfter(morningCutoff)
                || (!departure.isBefore(LocalTime.NOON) && !departure.isAfter(afternoonCutoff));
    }

    public static boolean arePhotosOnTime(Window window, long[] capturedAt, long checkedAt) {
        if (capturedAt == null || capturedAt.length != PHOTO_COUNT) return false;
        for (long timestamp : capturedAt) {
            if (!window.contains(timestamp) || timestamp > checkedAt) return false;
        }
        // Uploading can finish after the deadline; all required photo capture times must be within it.
        return true;
    }

    public static String normalizePlate(String plate) {
        return plate == null ? "" : plate.toUpperCase(Locale.US).replaceAll("[^A-Z0-9]", "");
    }

    public static boolean isExcluded(String status) {
        return "Cancelled".equalsIgnoreCase(status) || "No Show".equalsIgnoreCase(status);
    }

    public static final class Window {
        public final String date;
        public final String period;
        public final long startMillis;
        public final long endMillis;

        private Window(String date, String period, long startMillis, long endMillis) {
            this.date = date;
            this.period = period;
            this.startMillis = startMillis;
            this.endMillis = endMillis;
        }

        public boolean contains(long instant) {
            return instant >= startMillis && instant <= endMillis;
        }

        public boolean sameAs(Window other) {
            return date.equals(other.date) && period.equals(other.period);
        }

        public String displayLabel() {
            DateTimeFormatter clock = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
            return date + " • " + Instant.ofEpochMilli(startMillis).atZone(ZONE).format(clock)
                    + "–" + Instant.ofEpochMilli(endMillis).atZone(ZONE).format(clock) + " (Manila time)";
        }

        public String opensAt() {
            return Instant.ofEpochMilli(startMillis).atZone(ZONE)
                    .format(DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.US));
        }

        public String closesAt() {
            return Instant.ofEpochMilli(endMillis).atZone(ZONE)
                    .format(DateTimeFormatter.ofPattern("MMM d, h:mm a", Locale.US));
        }
    }
}
