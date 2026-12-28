package io.github.temporalrift.systemtest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

/** Continue the Eraser, Prophet, Revisionist traces. Only the first era is contested. */
record LineupEnding(TemporalRiftScenario scenario, UUID gameId, List<Actor> players, boolean contested) {
    private static final LineupTrace QUIET = new LineupTrace(Lineup.EPR, false);
    private static final int FINAL_ERA = 5;

    String verify() {
        try (var probe = new KafkaEventProbe();
                var injector = new KafkaFaultInjector()) {
            playEra(2);
            var settlement = probe.awaitSettlement(gameId, 2);
            KafkaMetrics.awaitConsumption(injector.redeliver(settlement));
            players.forEach(player -> verifyLedger(player, 2));
            playEra(3);
            // Repeat the same delivery after a later era has settled.
            KafkaMetrics.awaitConsumption(injector.redeliver(settlement));
            players.forEach(player -> verifyLedger(player, 3));
        }
        playEra(4);
        playEra(FINAL_ERA);
        for (var player : players) {
            verifyEnding(player);
        }
        return " · era 2 replayed twice" + (contested ? " · final 4–2–1, sole winner" : " · final 3–3–1, shared win");
    }

    private void playEra(int era) {
        selectHands(era);
        for (int round = 1; round <= 3; round++) {
            play(era, round);
        }
        for (var player : players) {
            verifyLedger(player, era);
        }
    }

    private void selectHands(int era) {
        for (var player : players) {
            var state = scenario.awaitPlayerStateBody(
                    player,
                    gameId,
                    view -> view.path("eraNumber").asInt() == era && view.hasNonNull("pendingHandSelection"),
                    "hand offer in era " + era);
            var offer = state.path("pendingHandSelection");
            int count = offer.path("requiredSelectionCount").asInt();
            assertThat(count).isBetween(4, 6);
            var selected = offer.path("cards").values().stream()
                    .limit(count)
                    .map(card -> UUID.fromString(card.path("cardInstanceId").asText()))
                    .toList();
            scenario.as(player).selectHand(gameId, era, selected).assertStatus(202);
        }
    }

    private void play(int era, int round) {
        for (var seat : Lineup.EPR.seats()) {
            var player = players.get(seat.seatIndex());
            var state = scenario.awaitPlayerStateBody(
                    player,
                    gameId,
                    view -> view.path("eraNumber").asInt() == era
                            && ("ACTION_ROUND_" + round)
                                    .equals(view.path("phase").asText())
                            && view.path("activeEvents").size() == players.size(),
                    "era " + era + " round " + round);
            if (delta(seat.faction(), era) == 0) {
                scenario.as(player)
                        .lockPlan(gameId, era, round, UUID.randomUUID())
                        .assertStatus(202);
            } else {
                var plan = QUIET.plan(seat, round, state);
                scenario.as(player).submitPlan(gameId, era, round, plan).assertStatus(202);
            }
        }
    }

    private int delta(Lineup.Faction faction, int era) {
        return switch (faction) {
            case ERASERS -> era <= (contested ? 4 : 3) ? 1 : 0;
            case PROPHETS -> era <= 3 && (era > 1 || !contested) ? 1 : 0;
            case REVISIONISTS -> era == 1 ? 1 : 0;
            default -> throw new IllegalArgumentException("Unexpected ending seat");
        };
    }

    private void verifyLedger(Actor player, int lastEra) {
        var history = scenario.awaitScoreHistory(
                player, gameId, ledger -> ledger.eras().size() == lastEra, "banked era " + lastEra);
        for (var seat : Lineup.EPR.seats()) {
            int total = 0;
            for (int era = 1; era <= lastEra; era++) {
                var snapshot = history.eras().get(era - 1);
                assertThat(snapshot.eraNumber()).isEqualTo(era);
                assertThat(snapshot.marks()).hasSameSizeAs(players);
                int change = delta(seat.faction(), era);
                total += change;
                assertThat(snapshot.marks().get(seat.seatIndex()))
                        .isEqualTo(new TemporalRiftScenario.Mark(seat.playerId(), change, total));
            }
        }
    }

    private void verifyEnding(Actor player) {
        var view = scenario.awaitPlayerStateBody(
                player,
                gameId,
                state -> "GAME_ENDED".equals(state.path("phase").asText()) && state.hasNonNull("result"),
                "terminal reveal after five settlements");
        assertThat(view.path("eraNumber").asInt()).isEqualTo(FINAL_ERA);
        assertThat(view.hasNonNull("pendingHandSelection")).isFalse();
        var result = view.path("result");
        assertThat(result.path("endReason").asText()).isEqualTo("TIMELINE_STABILIZED");
        assertThat(result.path("revealBoundary").asText()).isEqualTo("FACTIONS_AND_SCORES_PUBLIC");
        var winners = result.path("winners").values().stream()
                .map(LineupEnding::playerId)
                .toList();
        var expected =
                players.stream().limit(contested ? 1 : 2).map(Actor::playerId).toList();
        assertThat(winners).containsExactlyInAnyOrderElementsOf(expected);
        var finalScores = result.path("finalScores").values();
        assertThat(finalScores)
                .extracting(LineupEnding::playerId)
                .containsExactlyInAnyOrderElementsOf(
                        players.stream().map(Actor::playerId).toList());
        var totals = contested ? List.of(4, 2, 1) : List.of(3, 3, 1);
        for (var score : finalScores) {
            var seat = players.stream().map(Actor::playerId).toList().indexOf(playerId(score));
            assertThat(score.path("objectiveMarks").asInt(-1)).isEqualTo(totals.get(seat));
        }
    }

    private static UUID playerId(JsonNode row) {
        return UUID.fromString(row.path("playerId").asText());
    }
}
