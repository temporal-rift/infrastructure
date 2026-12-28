package io.github.temporalrift.systemtest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

class LineupTest {
    @Test
    void everyTraceKeepsAnIdleSeatUntilAllPrivateReceiptsHaveBeenRead() {
        for (var table : Lineup.values()) {
            for (var trace : List.of(new LineupTrace(table, false), new LineupTrace(table, true))) {
                var seats = table.seats();
                assertThat(seats).anyMatch(seat -> trace.objectiveRound(seat) == 2);
                assertThat(seats)
                        .filteredOn(seat -> !trace.targetsErasedDestination(seat))
                        .filteredOn(seat -> !trace.reweaves(seat))
                        .anyMatch(seat -> trace.objectiveRound(seat) == 1
                                && !trace.reserves(seat)
                                && !trace.neededCards(seat).contains("NULLIFY")
                                && !trace.neededCards(seat).contains("STALL"));
            }
        }
    }

    @Test
    void everyTraceHasOneObjectivePerSeatAndOnlyOneDenialWhenContested() {
        for (var table : Lineup.values()) {
            var independent = new LineupTrace(table, false);
            var contested = new LineupTrace(table, true);
            var seats = table.seats();
            assertThat(seats).extracting(independent::eventIndex).doesNotHaveDuplicates();
            assertThat(seats)
                    .allSatisfy(
                            seat -> assertThat(independent.expectedMarks(seat)).isOne());
            assertThat(seats)
                    .filteredOn(seat -> contested.expectedMarks(seat) == 0)
                    .hasSize(1);
            assertThat(seats)
                    .filteredOn(seat -> seat.faction() == Lineup.Faction.ERASERS
                            || contested.neededCards(seat).contains("STALL"))
                    .hasSize(1);
        }
    }

    @Test
    void coversEveryDistinctTableExactlyOnce() {
        var tables = Arrays.stream(Lineup.values()).map(Lineup::seats).toList();
        var counts = tables.stream().collect(Collectors.groupingBy(List::size, Collectors.counting()));
        assertThat(counts).containsExactlyInAnyOrderEntriesOf(Map.of(3, 10L, 4, 5L, 5, 1L));
        var combinations = new HashSet<Set<Lineup.Faction>>();
        for (var table : tables) {
            assertThat(table).extracting(Lineup.Seat::playerId).doesNotHaveDuplicates();
            var factions = table.stream().map(Lineup.Seat::faction).collect(Collectors.toSet());
            assertThat(factions).hasSameSizeAs(table);
            combinations.add(factions);
        }
        assertThat(combinations).hasSize(tables.size());
    }
}
