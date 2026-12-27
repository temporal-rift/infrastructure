package io.github.temporalrift.systemtest;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** One fresh, isolated deployment per case. Only the operator can select the seats or advance time. */
class LineupIT {
    private static final String CONTROL = "/internal/simulation/v1/";
    private static final List<Integer> PORTS = List.of(18082, 18081, 18080);
    private final JsonHttpClient control = new JsonHttpClient();
    private final TemporalRiftScenario scenario = new TemporalRiftScenario();

    @Test
    void pinnedPlayersRecoverTheirFactionAndReachTheNextRound() throws IOException {
        var lineup = Lineup.valueOf(System.getProperty("lineup"));
        var players = lineup.seats().stream().map(Lineup.Seat::player).toList();
        var operatorId = UUID.randomUUID();
        var operator = new Actor(operatorId, "Operator", TestJwt.forController(operatorId));
        configure(lineup, operator, players.getFirst());
        var gameId = scenario.startGame(players);
        for (var seat : lineup.seats()) {
            var player = players.get(seat.seatIndex());
            var state = scenario.awaitPlayerStateBody(
                    player,
                    gameId,
                    view -> view.hasNonNull("pendingHandSelection"),
                    "private offer for seat " + seat.seatIndex());
            assertThat(state.path("myFaction").asText())
                    .isEqualTo(seat.faction().name());
            scenario.selectHand(player, gameId);
        }

        var opening = scenario.awaitPlayerStateBody(
                players.getFirst(),
                gameId,
                state -> inRound(state, 1) || state.path("deadlines").hasNonNull("declarationExpiresAt"),
                "first round or declaration deadline");
        if (!inRound(opening, 1)) {
            advance(
                    operator,
                    opening.path("deadlines").path("declarationExpiresAt").asText());
        }
        for (var player : players) {
            scenario.awaitPlayerStateBody(player, gameId, state -> inRound(state, 1), "first round");
            scenario.as(player).lockPlan(gameId, 1, 1, UUID.randomUUID()).assertStatus(202);
        }
        for (var player : players) {
            var state = scenario.awaitPlayerStateBody(player, gameId, view -> inRound(view, 2), "second round");
            assertThat(state.path("readyPlayerIds").size()).isZero();
            assertThat(state.path("myRoundPlan").hasNonNull("planId")).isFalse();
        }
    }

    private void configure(Lineup lineup, Actor operator, Actor participant) throws IOException {
        var json = new ObjectMapper();
        var root = Path.of("target", "lineups", lineup.name());
        var manifest = json.readTree(Files.readString(root.resolve("manifest.json")));
        assertThat(manifest.path("experiment").asText()).isEqualTo(lineup.name());
        var rules = json.readTree(Files.readString(root.resolve("effective-rules.json")));
        var context = Map.of(
                "schemaVersion",
                1,
                "caseKey",
                manifest.path("case").asText(),
                "seed",
                "42",
                "entropyVersion",
                "SHA256_V1",
                "manifestDigest",
                System.getProperty("manifestDigest"),
                "rules",
                rules,
                "rulesDigest",
                manifest.path("effectiveRulesDigest").asText(),
                "logicalTime",
                "2026-03-01T10:00:00Z",
                "seats",
                lineup.seats());
        for (int port : PORTS) {
            var endpoint = endpoint(port, "execution");
            assertThat(control.put(endpoint, participant, context).status()).isEqualTo(403);
            var checkpoint =
                    control.put(endpoint, operator, context).assertStatus(200).body();
            assertThat(checkpoint.path("caseKey").asText())
                    .isEqualTo(manifest.path("case").asText());
            assertThat(checkpoint.path("rulesDigest")).isEqualTo(manifest.path("effectiveRulesDigest"));
        }
    }

    private void advance(Actor operator, String target) {
        for (int port : PORTS) {
            var checkpoint = control.get(endpoint(port, "checkpoint"), operator)
                    .assertStatus(200)
                    .body();
            control.put(
                            endpoint(port, "clock"),
                            operator,
                            Map.of(
                                    "expectedRevision",
                                    checkpoint.path("revision").asLong(),
                                    "operationId",
                                    UUID.randomUUID(),
                                    "targetTime",
                                    target))
                    .assertStatus(200);
        }
    }

    private static URI endpoint(int port, String resource) {
        return URI.create("http://127.0.0.1:" + port + CONTROL + resource);
    }

    private static boolean inRound(JsonNode state, int round) {
        return state.path("eraNumber").asInt() == 1
                && ("ACTION_ROUND_" + round).equals(state.path("phase").asText());
    }
}
