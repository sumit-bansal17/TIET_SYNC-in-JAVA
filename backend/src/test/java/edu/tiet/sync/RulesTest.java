package edu.tiet.sync;

import static org.junit.jupiter.api.Assertions.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class RulesTest {
    private static final List<String> STATUSES = List.of("PENDING", "ACCEPTED", "REJECTED", "CANCELLED", "RESCHEDULE_PROPOSED");
    private static final Set<String> TRANSITIONS = Set.of("PENDING:ACCEPTED", "PENDING:REJECTED", "PENDING:CANCELLED",
        "PENDING:RESCHEDULE_PROPOSED", "RESCHEDULE_PROPOSED:PENDING", "RESCHEDULE_PROPOSED:CANCELLED");

    static Stream<Arguments> statusPairs() {
        return STATUSES.stream().flatMap(from -> STATUSES.stream().map(to -> Arguments.of(from, to, TRANSITIONS.contains(from + ":" + to))));
    }

    @ParameterizedTest(name = "TC-TRANS {0} → {1}, allowed={2}")
    @MethodSource("statusPairs")
    void consultationStatusTransitions(String from, String to, boolean allowed) {
        if (allowed) assertDoesNotThrow(() -> Meetings.transition(from, to));
        else {
            var error = assertThrows(Web.ApiError.class, () -> Meetings.transition(from, to));
            assertEquals(409, error.status);
            assertEquals("Invalid status transition: " + from + " → " + to, error.getMessage());
        }
    }

    static Stream<Arguments> dates() {
        return Stream.of(Arguments.of("2028-02-29", true), Arguments.of("2026-02-29", false),
            Arguments.of("2026-11-31", false), Arguments.of("2026-11-16T00:00:00Z", false), Arguments.of(null, false));
    }

    @ParameterizedTest(name = "TC-VAL date {0}, valid={1}")
    @MethodSource("dates")
    void validatesMeetingDates(String date, boolean valid) {
        assertEquals(valid, Meetings.validDate(date));
    }

    @Test
    void fixedSlotsHaveAdjacentBoundaries() {
        assertEquals(13, Schedule.SLOTS.size());
        assertTrue(Schedule.SLOTS.stream().allMatch(Meetings::validSlot));
        assertFalse(Meetings.validSlot("00:00-00:30"));
        assertFalse(Meetings.validSlot(null));
        for (int index = 1; index < Schedule.SLOTS.size(); index++) {
            assertEquals(Schedule.time(Schedule.slot(index - 1), true), Schedule.time(Schedule.slot(index), false));
        }
        assertEquals("13:00", Schedule.time("12:10-1:00", true));
        assertEquals("18:50", Schedule.time(Schedule.SLOTS.getLast(), true));
        for (String date : List.of("2026-11-16", "2026-11-21", "2026-11-22")) {
            int day = LocalDate.parse(date).getDayOfWeek().getValue() - 1;
            assertEquals(List.of("Monday", "Saturday", "Sunday").get(day == 0 ? 0 : day - 4), Schedule.dayName(day));
        }
    }

    @Test
    void bcryptHashesAndVerifiesUnicodePasswords() {
        String password = "TIET password आ";
        String hash = Accounts.hash(password, 4);
        assertFalse(hash.contains(password));
        assertTrue(Accounts.matches(password, hash));
        assertFalse(Accounts.matches("Wrong password", hash));
        String longPassword = "a".repeat(80);
        assertTrue(Accounts.matches(longPassword, Accounts.hash(longPassword, 4)));
    }
}
