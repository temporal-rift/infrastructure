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
