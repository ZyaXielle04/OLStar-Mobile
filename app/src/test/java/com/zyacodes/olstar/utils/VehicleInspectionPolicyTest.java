package com.zyacodes.olstar.utils;

import org.junit.Test;

import java.time.Instant;
import java.time.LocalTime;
import java.util.Arrays;
import java.util.TimeZone;

import static org.junit.Assert.*;

public class VehicleInspectionPolicyTest {
    @Test public void inspectionPathGroupsPeriodUnderDateBeforeTheCarAndDriver() {
        VehicleInspectionPolicy.Window pm = VehicleInspectionPolicy.windowFor("2026-10-27", "6PM");
        VehicleInspectionPolicy.Window am = VehicleInspectionPolicy.windowFor("2026-10-27", "2AM");
        String vehicleKey = VehicleInspectionPolicy.normalizePlate("NLT-1055");
        assertEquals("vehicleInspections/2026-10-27/PM/NLT1055/driver-123",
                VehicleInspectionPolicy.inspectionPath(pm, vehicleKey, "driver-123"));
        assertEquals("vehicleInspections/2026-10-27/AM/NLT1055/driver-456",
                VehicleInspectionPolicy.inspectionPath(am, vehicleKey, "driver-456"));
    }

    @Test public void midnightAndNoonStartSeparateWindows() {
        VehicleInspectionPolicy.Window am = VehicleInspectionPolicy.windowFor("2026-10-26", "12MN");
        VehicleInspectionPolicy.Window pm = VehicleInspectionPolicy.windowFor("2026-10-26", "12Noon");
        assertEquals("AM", am.period);
        assertEquals("PM", pm.period);
        assertTrue(am.endMillis < pm.startMillis);
        assertFalse(am.sameAs(pm));
    }

    @Test public void morningTripsIncludeTheSixAmCutoff() {
        assertTrue(withTestingCutoffs("12:00AM"));
        assertTrue(withTestingCutoffs("3:00AM"));
        assertTrue(withTestingCutoffs("4:00AM"));
        assertTrue(withTestingCutoffs("5:59AM"));
        assertTrue(withTestingCutoffs("6:00AM"));
        assertFalse(withTestingCutoffs("6:01AM"));
        assertFalse(withTestingCutoffs("7:00AM"));
        assertFalse(withTestingCutoffs("11:59AM"));
    }

    @Test public void afternoonTripsIncludeTheSixPmCutoff() {
        assertTrue(withTestingCutoffs("12NN"));
        assertTrue(withTestingCutoffs("3:00PM"));
        assertTrue(withTestingCutoffs("4:00PM"));
        assertTrue(withTestingCutoffs("5:59PM"));
        assertTrue(withTestingCutoffs("6:00PM"));
        assertFalse(withTestingCutoffs("6:01PM"));
        assertFalse(withTestingCutoffs("7:00PM"));
        assertFalse(withTestingCutoffs("11:59PM"));
    }

    private boolean withTestingCutoffs(String time) {
        return VehicleInspectionPolicy.isWithinPhotoCutoff(time, LocalTime.of(6, 0), LocalTime.of(18, 0));
    }

    @Test public void configuredCutoffsIncludeTripsExactlyAtThoseTimes() {
        assertTrue(VehicleInspectionPolicy.isWithinPhotoCutoff(VehicleInspectionPolicy.MORNING_CUTOFF.toString()));
        assertTrue(VehicleInspectionPolicy.isWithinPhotoCutoff(VehicleInspectionPolicy.AFTERNOON_CUTOFF.toString()));
        assertFalse(VehicleInspectionPolicy.isWithinPhotoCutoff(VehicleInspectionPolicy.MORNING_CUTOFF.plusMinutes(1).toString()));
        assertFalse(VehicleInspectionPolicy.isWithinPhotoCutoff(VehicleInspectionPolicy.AFTERNOON_CUTOFF.plusMinutes(1).toString()));
    }

    @Test public void productionCutoffsIncludeThreeAmAndThreePmButExcludeLaterTrips() {
        LocalTime morning = LocalTime.of(3, 0);
        LocalTime afternoon = LocalTime.of(15, 0);
        assertTrue(VehicleInspectionPolicy.isWithinPhotoCutoff("3:00AM", morning, afternoon));
        assertTrue(VehicleInspectionPolicy.isWithinPhotoCutoff("3:00PM", morning, afternoon));
        assertFalse(VehicleInspectionPolicy.isWithinPhotoCutoff("3:01AM", morning, afternoon));
        assertFalse(VehicleInspectionPolicy.isWithinPhotoCutoff("3:01PM", morning, afternoon));
    }

    @Test public void reportedSixPmTripQualifiesForTheCorrectCarAndWindow() {
        VehicleInspectionPolicy.Window window = VehicleInspectionPolicy.windowFor("2026-10-27", "6PM");
        assertEquals("2026-10-27", window.date);
        assertEquals("PM", window.period);
        assertEquals("NLT1055", VehicleInspectionPolicy.normalizePlate("NLT-1055"));
        assertTrue(withTestingCutoffs("6PM"));
    }

    @Test public void existingScheduleFormatsAreAccepted() {
        assertEquals(LocalTime.NOON, VehicleInspectionPolicy.parseTime("12Noon"));
        assertEquals(LocalTime.MIDNIGHT, VehicleInspectionPolicy.parseTime("12MN"));
        assertEquals(LocalTime.of(14, 30), VehicleInspectionPolicy.parseTime("2:30 pm"));
        assertEquals(LocalTime.of(2, 30), VehicleInspectionPolicy.parseTime("02:30"));
        assertEquals(LocalTime.of(14, 30), VehicleInspectionPolicy.parseTime("14:30:00"));
        assertEquals(LocalTime.of(2, 0), VehicleInspectionPolicy.parseTime("2AM"));
    }

    @Test public void capturedPhotosMustBeTakenBetweenOpeningAndTheDeadline() {
        VehicleInspectionPolicy.Window am = VehicleInspectionPolicy.windowFor("2026-10-26", "2:00AM");
        assertFalse(am.contains(am.startMillis - 1));
        assertTrue(am.contains(am.startMillis));
        assertTrue(am.contains(am.endMillis - 1));
        assertTrue(am.contains(am.endMillis));
        assertFalse(am.contains(am.endMillis + 1));
    }

    @Test public void photoWindowDoesNotDependOnDeviceTimezone() {
        TimeZone previous = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"));
            VehicleInspectionPolicy.Window am = VehicleInspectionPolicy.windowFor("2026-10-26", "2:00AM",
                    LocalTime.of(6, 0), LocalTime.of(18, 0));
            assertEquals(Instant.parse("2026-10-25T16:00:00Z").toEpochMilli(), am.startMillis);
            assertEquals(Instant.parse("2026-10-25T22:00:00Z").toEpochMilli(), am.endMillis);
        } finally {
            TimeZone.setDefault(previous);
        }
    }

    @Test public void midnightStartsANewDateAndYear() {
        VehicleInspectionPolicy.Window before = VehicleInspectionPolicy.windowFor("2026-12-31", "11:59PM");
        VehicleInspectionPolicy.Window after = VehicleInspectionPolicy.windowFor("2027-01-01", "12:00AM");
        assertTrue(before.endMillis < after.startMillis);
        assertFalse(before.sameAs(after));
    }

    @Test public void sameCarReusesTheWindowButDifferentWindowsDoNot() {
        assertTrue(VehicleInspectionPolicy.windowFor("2026-10-26", "12:00AM")
                .sameAs(VehicleInspectionPolicy.windowFor("2026-10-26", "11:00AM")));
        assertFalse(VehicleInspectionPolicy.windowFor("2026-10-26", "11:00AM")
                .sameAs(VehicleInspectionPolicy.windowFor("2026-10-26", "12:00PM")));
        assertEquals("ABC1234", VehicleInspectionPolicy.normalizePlate("abc-1234"));
        assertEquals("ABC1234", VehicleInspectionPolicy.normalizePlate("ABC 1234"));
        assertNotEquals(VehicleInspectionPolicy.normalizePlate("ABC1234"),
                VehicleInspectionPolicy.normalizePlate("ABC1235"));
    }

    @Test public void testingCaptureWindowsEndAtSixAmAndSixPm() {
        VehicleInspectionPolicy.Window am = VehicleInspectionPolicy.windowFor("2026-10-27", "6AM",
                LocalTime.of(6, 0), LocalTime.of(18, 0));
        VehicleInspectionPolicy.Window pm = VehicleInspectionPolicy.windowFor("2026-10-27", "6PM",
                LocalTime.of(6, 0), LocalTime.of(18, 0));
        assertTrue(am.contains(Instant.parse("2026-10-26T16:00:00Z").toEpochMilli())); // Midnight
        assertTrue(am.contains(Instant.parse("2026-10-26T22:00:00Z").toEpochMilli())); // 6 AM
        assertFalse(am.contains(Instant.parse("2026-10-26T22:00:00.001Z").toEpochMilli()));
        assertTrue(pm.contains(Instant.parse("2026-10-27T04:00:00Z").toEpochMilli())); // Noon
        assertTrue(pm.contains(Instant.parse("2026-10-27T10:00:00Z").toEpochMilli())); // 6 PM
        assertFalse(pm.contains(Instant.parse("2026-10-27T10:00:00.001Z").toEpochMilli()));
        assertEquals("2026-10-27 • 12:00 PM–6:00 PM (Manila time)", pm.displayLabel());
    }

    @Test public void productionCaptureWindowsEndAtThreeAmAndThreePm() {
        VehicleInspectionPolicy.Window am = VehicleInspectionPolicy.windowFor("2026-10-27", "3AM",
                LocalTime.of(3, 0), LocalTime.of(15, 0));
        VehicleInspectionPolicy.Window pm = VehicleInspectionPolicy.windowFor("2026-10-27", "3PM",
                LocalTime.of(3, 0), LocalTime.of(15, 0));
        assertTrue(am.contains(Instant.parse("2026-10-26T19:00:00Z").toEpochMilli())); // 3 AM
        assertFalse(am.contains(Instant.parse("2026-10-26T19:00:00.001Z").toEpochMilli()));
        assertFalse(am.contains(Instant.parse("2026-10-26T22:00:00Z").toEpochMilli())); // 6 AM
        assertTrue(pm.contains(Instant.parse("2026-10-27T07:00:00Z").toEpochMilli())); // 3 PM
        assertFalse(pm.contains(Instant.parse("2026-10-27T07:00:00.001Z").toEpochMilli()));
        assertFalse(pm.contains(Instant.parse("2026-10-27T10:00:00Z").toEpochMilli())); // 6 PM
        assertEquals("2026-10-27 • 12:00 PM–3:00 PM (Manila time)", pm.displayLabel());
    }

    @Test public void qualifyingTripsAndCaptureDeadlinesUseTheSameCutoffs() {
        for (LocalTime morning : new LocalTime[]{LocalTime.of(3, 0), LocalTime.of(6, 0)}) {
            LocalTime afternoon = morning.plusHours(12);
            for (String time : new String[]{"12AM", "3AM", "4AM", "6AM", "7AM", "12NN", "3PM", "4PM", "6PM", "7PM"}) {
                VehicleInspectionPolicy.Window window = VehicleInspectionPolicy.windowFor("2026-10-27", time,
                        morning, afternoon);
                long departure = java.time.LocalDate.parse("2026-10-27")
                        .atTime(VehicleInspectionPolicy.parseTime(time)).atZone(VehicleInspectionPolicy.ZONE)
                        .toInstant().toEpochMilli();
                assertEquals(time + " with cutoff " + morning,
                        window.contains(departure),
                        VehicleInspectionPolicy.isWithinPhotoCutoff(time, morning, afternoon));
            }
        }
    }

    @Test public void photosTakenBeforeDeadlineCanFinishUploadingAfterIt() {
        VehicleInspectionPolicy.Window window = VehicleInspectionPolicy.windowFor("2026-10-27", "2PM",
                LocalTime.of(3, 0), LocalTime.of(15, 0));
        long before = window.endMillis - 60_000;
        long[] times = new long[VehicleInspectionPolicy.MEDIA_COUNT];
        Arrays.fill(times, before);
        assertTrue(VehicleInspectionPolicy.areMediaOnTime(window, times, window.endMillis + 10 * 60_000));
    }

    @Test public void oneLatePhotoPreventsCompletingTheInspection() {
        VehicleInspectionPolicy.Window window = VehicleInspectionPolicy.windowFor("2026-10-27", "2PM",
                LocalTime.of(3, 0), LocalTime.of(15, 0));
        for (int index = 0; index < VehicleInspectionPolicy.MEDIA_COUNT; index++) {
            long[] times = new long[VehicleInspectionPolicy.MEDIA_COUNT];
            Arrays.fill(times, window.endMillis);
            times[index] = window.endMillis + 1;
            assertFalse("Late photo at slot " + index,
                    VehicleInspectionPolicy.areMediaOnTime(window, times, window.endMillis + 60_000));
        }
    }

    @Test public void missingOrFuturePhotosCannotSatisfyTheInspection() {
        VehicleInspectionPolicy.Window window = VehicleInspectionPolicy.windowFor("2026-10-27", "2PM",
                LocalTime.of(3, 0), LocalTime.of(15, 0));
        long now = window.startMillis + 60_000;
        for (int index = 0; index < VehicleInspectionPolicy.MEDIA_COUNT; index++) {
            long[] times = new long[VehicleInspectionPolicy.MEDIA_COUNT];
            Arrays.fill(times, now);
            times[index] = 0;
            assertFalse("Missing photo at slot " + index,
                    VehicleInspectionPolicy.areMediaOnTime(window, times, now));
            times[index] = now + 1;
            assertFalse("Future photo at slot " + index,
                    VehicleInspectionPolicy.areMediaOnTime(window, times, now));
        }
    }

    @Test public void photoSlotsMatchRequiredViewsAndCounts() {
        int[] counts = new int[VehicleInspectionPolicy.SIDES.length];
        for (int index = 0; index < VehicleInspectionPolicy.PHOTO_COUNT; index++) {
            int side = VehicleInspectionPolicy.sideIndex(index);
            counts[side]++;
            assertEquals("photo" + counts[side], VehicleInspectionPolicy.photoKey(index));
        }
        assertArrayEquals(new int[]{2, 2, 4, 4, 2}, counts);
    }

    @Test public void allFourteenPhotosAndTheVideoAreRequired() {
        VehicleInspectionPolicy.Window window = VehicleInspectionPolicy.windowFor("2026-10-27", "2PM");
        long now = window.startMillis + 60_000;
        assertFalse(VehicleInspectionPolicy.areMediaOnTime(window, null, now));
        for (int count : new int[]{8, 13, 14, 15, 16}) {
            long[] times = new long[count];
            Arrays.fill(times, now);
            assertEquals("Photo count " + count, count == VehicleInspectionPolicy.MEDIA_COUNT,
                    VehicleInspectionPolicy.areMediaOnTime(window, times, now));
        }
    }

    @Test public void cancelledTripsDoNotTriggerButCompletedTripsRetainTheRequirement() {
        assertTrue(VehicleInspectionPolicy.isExcluded("Cancelled"));
        assertTrue(VehicleInspectionPolicy.isExcluded("No Show"));
        assertFalse(VehicleInspectionPolicy.isExcluded("Pending"));
        assertFalse(VehicleInspectionPolicy.isExcluded("Completed"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void missingTripTimeIsNotSilentlyExempted() {
        VehicleInspectionPolicy.parseTime(null);
    }

    @Test(expected = IllegalArgumentException.class)
    public void malformedTripTimeIsNotSilentlyExempted() {
        VehicleInspectionPolicy.parseTime("TBD");
    }
}
