package io.github.temporalrift.systemtest;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
    private static final ObjectMapper JSON = new ObjectMapper();
    private final JsonHttpClient control = new JsonHttpClient();
    private final TemporalRiftScenario scenario = new TemporalRiftScenario();
    private final LineupTrace trace = LineupTrace.requested();
    private ReservationCheck reservation;
    private final Lineup lineup = trace.lineup();
    private final Map<UUID, String> commitmentEvents = new LinkedHashMap<>();

    @Test
    void everySeatRecoversOnlyItsOwnPlanAndEvaluation() throws IOException {
        var players = lineup.seats().stream().map(Lineup.Seat::player).toList();
        var operatorId = UUID.randomUUID();
        var operator = new Actor(operatorId, "Operator", TestJwt.forController(operatorId));
        configure(operator, players.getFirst());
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
            selectHand(seat, player, gameId, state.path("pendingHandSelection"));
        }
        declareCampaign(players, gameId);
        for (int round = 1; round <= 3; round++) {
            playRound(players, gameId, round, operator);
        }
        var result = verifyFirstEra(players, gameId);
        try (var probe = new KafkaEventProbe();
                var injector = new KafkaFaultInjector()) {
            var reversed = probe.reversedEvidence(gameId);
            injector.redeliver(reversed.getFirst());
            KafkaMetrics.awaitConsumption(injector.redeliver(reversed.getLast()));
        }
        assertThat(verifyFirstEra(players, gameId).toString()).isEqualTo(result.toString());
        result.append(" · reversed replay verified");
        if (lineup == Lineup.EPW && !trace.contested()) {
            new TapestryCheck(scenario, gameId, players).verify();
            result.append(" · Tapestry blocked erasure · three links confirmed ");
        }
        if (trace.thresholdCampaign()) {
            verifySuccessors(players, gameId);
            result.append(" · Rally 40 → 50 with PUSH I · both Weaver successors available ");
        }
        DeadHeatCheck.forTrace(trace).ifPresent(check -> result.append(check.verify(scenario, gameId, players)));
        if (lineup == Lineup.EPR) {
            var ending = new LineupEnding(scenario, gameId, players, trace.contested());
            result.append(ending.verify());
        }
        Files.writeString(
                Path.of("target", "lineups", lineup.name(), "result.md"),
                "%s %s · expected/actual marks by seat %s · privacy checked at every seat · manifest `%s`%n%n"
                        .formatted(lineup, trace.mode(), result, System.getProperty("manifestDigest")));
    }

    private void verifySuccessors(List<Actor> players, UUID gameId) {
        var weaver = lineup.seats().stream()
                .filter(seat -> seat.faction() == Lineup.Faction.WEAVERS)
                .findFirst()
                .orElseThrow();
        for (var player : players) {
            var view = scenario.awaitPlayerStateBody(
                    player,
                    gameId,
                    state -> state.path("weaverConnection").path("eraNumber").asInt() == 2
                            && state.path("activeEvents").size() == players.size(),
                    "public second-era Weaver options");
            var connection = view.path("weaverConnection");
            assertThat(connection.path("playerId").asText())
                    .isEqualTo(weaver.playerId().toString());
            assertThat(connection.path("activeLinks").path(0).path("eventId").asText())
                    .isEqualTo(commitmentEvents.get(weaver.playerId()));
            var themes = connection.path("successorThemes").values();
            assertThat(themes).hasSize(2).doesNotHaveDuplicates();
            var matches = view.path("activeEvents").values().stream()
                    .filter(event -> themes.contains(event.required("theme")))
                    .toList();
            assertThat(matches)
                    .extracting(event -> event.required("theme"))
                    .containsExactlyInAnyOrderElementsOf(themes);
            assertThat(connection.path("openingMatchingEventIds").values())
                    .containsExactlyInAnyOrderElementsOf(matches.stream()
                            .map(event -> event.required("eventId"))
                            .toList());
        }
    }

    private void selectHand(Lineup.Seat seat, Actor player, UUID gameId, JsonNode offer) {
        var needed = trace.neededCards(seat);
        var cards = offer.path("cards").values();
        int count = offer.path("requiredSelectionCount").asInt();
        assertThat(count).isBetween(4, Math.min(6, cards.size()));
        var ids = new LinkedHashSet<UUID>();
        for (var type : needed) {
            var card = cards.stream()
                    .filter(item -> type.equals(item.path("cardType").asText()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Missing fixture card " + type));
            ids.add(UUID.fromString(card.path("cardInstanceId").asText()));
        }
        for (var card : cards) {
            if (ids.size() == count) {
                break;
            }
            ids.add(UUID.fromString(card.path("cardInstanceId").asText()));
        }
        scenario.as(player).selectHand(gameId, 1, List.copyOf(ids)).assertStatus(202);
    }

    private void declareCampaign(List<Actor> players, UUID gameId) {
        for (var seat : lineup.seats()) {
            if (seat.faction() == Lineup.Faction.ACTIVISTS) {
                var player = players.get(seat.seatIndex());
                var state = scenario.awaitPlayerStateBody(
                        player,
                        gameId,
                        view -> view.path("deadlines").hasNonNull("declarationExpiresAt")
                                && view.path("activeEvents").size() == players.size(),
                        "declaration window");
                var event = state.path("activeEvents").get(seat.seatIndex());
                scenario.as(player)
                        .declareRally(
                                gameId,
                                1,
                                UUID.fromString(event.path("eventId").asText()),
                                UUID.fromString(LineupTrace.outcome(event, 0)))
                        .assertStatus(202);
            }
        }
    }

    private void playRound(List<Actor> players, UUID gameId, int round, Actor operator) {
        var plans = new LinkedHashMap<UUID, Map<String, Object>>();
        String deadline = null;
        for (int position = 0; position < players.size(); position++) {
            var seat = lineup.seats().get((position + round - 1) % players.size());
            var player = players.get(seat.seatIndex());
            if (round > 1 && trace.reweaves(seat)) {
                if (round == 3 && trace.cancelsMove()) {
                    verifySurvivingPush(player, gameId);
                } else {
                    verifyPendingLink(
                            player, gameId, round, round == 2 ? trace.anchorIndex(seat) : trace.eventIndex(seat));
                }
            }
            var state = scenario.awaitPlayerStateBody(
                    player,
                    gameId,
                    view -> inRound(view, round)
                            && view.path("deadlines").hasNonNull("actionRoundExpiresAt")
                            && view.path("activeEvents").size() == players.size()
                            && view.path("activeEvents")
                                    .get(0)
                                    .path("outcomes")
                                    .path(0)
                                    .hasNonNull("openingWeight")
                            && (!trace.reserves(seat) || ReservationCheck.ready(view, round)),
                    "opening in round " + round);
            trace.verifyOpening(state);
            if (round > 1 && trace.targetsErasedDestination(seat)) {
                // Both before and after the rejected move, X must remain the pending link.
                verifyPendingLink(player, gameId, round, trace.eventIndex(seat));
            }
            assertThat(state.path("myRoundPlan").hasNonNull("planId")).isFalse();
            var plan = trace.plan(seat, round, state);
            if (trace.reserves(seat) && round == 2) {
                reservation = ReservationCheck.capture(state, player.playerId(), trace.contested());
                plan.put("special", reservation.special());
            }
            if (round == 1) {
                commitmentEvents.put(
                        seat.playerId(),
                        state.path("activeEvents")
                                .get(trace.eventIndex(seat))
                                .path("eventId")
                                .asText());
            }
            // Keep one idle seat pending until every submitted receipt is verified.
            if (deadline == null && plan.size() == 1) {
                deadline = state.path("deadlines").path("actionRoundExpiresAt").asText();
                continue;
            }
            var accepted = scenario.as(player).submitPlan(gameId, 1, round, plan);
            assertThat(accepted.status())
                    .as("seat %d round %d", seat.seatIndex(), round)
                    .isEqualTo(202);
            assertThat(accepted.body().path("planId").asText())
                    .isEqualTo(plan.get("planId").toString());
            plans.put(player.playerId(), plan);
        }
        assertThat(deadline).as("idle seat deadline in round %d", round).isNotBlank();
        verifyReceipts(players, gameId, plans);
        advance(operator, deadline);
    }

    private void verifySurvivingPush(Actor player, UUID gameId) {
        var view = scenario.awaitPlayerStateBody(
                player,
                gameId,
                state -> inRound(state, 3) && pushVisible(state),
                "uncancelled PUSH moves the second branch of Y out of LOW");
        assertThat(view.path("weaverConnection").hasNonNull("pendingLink")).isFalse();
    }

    // Only round two publishes bands. No other plan touches Y, whose second outcome opens at 30.
    private static boolean pushVisible(JsonNode view) {
        var destination = view.path("activeEvents").get(0);
        var outcome = LineupTrace.outcome(destination, 1);
        return view.path("publicBands").values().stream()
                .filter(event -> event.path("eventId").equals(destination.required("eventId")))
                .filter(event -> event.path("observedInRound").asInt() == 2)
                .flatMap(event -> event.path("outcomes").values().stream())
                .anyMatch(branch -> outcome.equals(branch.path("outcomeId").asText())
                        && "MEDIUM".equals(branch.path("band").asText()));
    }

    private void verifyPendingLink(Actor player, UUID gameId, int round, int eventIndex) {
        scenario.awaitPlayerStateBody(
                player,
                gameId,
                view -> {
                    if (!inRound(view, round) || view.path("activeEvents").size() <= eventIndex) {
                        return false;
                    }

                    var event = view.path("activeEvents").get(eventIndex);
                    var link = view.path("weaverConnection").path("pendingLink");
                    return event.required("eventId").equals(link.path("eventId"))
                            && LineupTrace.outcome(event, 0)
                                    .equals(link.path("outcomeId").asText());
                },
                "pending Weaver link in round " + round);
    }

    private void verifyReceipts(List<Actor> players, UUID gameId, Map<UUID, Map<String, Object>> plans) {
        for (var player : players) {
            var own = plans.get(player.playerId());
            var view = scenario.awaitPlayerStateBody(
                    player,
                    gameId,
                    state -> state.path("readyPlayerIds").size() == plans.size()
                            && state.path("myRoundPlan").hasNonNull("planId") == (own != null),
                    "own receipt and ready seats");
            var receipt = view.path("myRoundPlan");
            assertThat(view.path("readyPlayerIds").values().stream()
                            .map(id -> UUID.fromString(id.asText()))
                            .toList())
                    .containsExactlyInAnyOrderElementsOf(plans.keySet());
            verifyPrivateSlots(receipt, own);
            for (var entry : plans.entrySet()) {
                var id = entry.getValue().get("planId").toString();
                if (entry.getKey().equals(player.playerId())) {
                    assertThat(receipt.path("planId").asText()).isEqualTo(id);
                } else {
                    assertThat(view.toString())
                            .withFailMessage("Another seat's plan identifier leaked")
                            .doesNotContain(id);
                }
            }
            checkVisibility(view);
            if (reservation != null) {
                reservation.verifyPrivacy(player, view);
            }
        }
    }

    private static void verifyPrivateSlots(JsonNode receipt, Map<String, Object> own) {
        for (var slot : List.of("card", "special")) {
            if (own != null && own.get(slot) instanceof Map<?, ?> submitted) {
                for (var field : submitted.entrySet()) {
                    boolean matches = receipt.path(slot)
                            .path(field.getKey().toString())
                            .equals(JSON.valueToTree(field.getValue()));
                    assertThat(matches)
                            .as("owner recovers submitted %s field %s", slot, field.getKey())
                            .isTrue();
                }
            } else {
                assertThat(receipt.hasNonNull(slot))
                        .as("no unsubmitted %s", slot)
                        .isFalse();
            }
        }
    }

    private static void checkVisibility(JsonNode state) {
        for (var event : state.path("activeEvents")) {
            for (var branch : event.path("outcomes")) {
                assertThat(branch.propertyNames())
                        .isSubsetOf(
                                "outcomeId", "description", "initialProbability", "openingWeight", "openingEligible");
            }
        }
        for (var event : state.path("publicBands")) {
            for (var branch : event.path("outcomes")) {
                assertThat(branch.propertyNames()).containsExactlyInAnyOrder("outcomeId", "band");
            }
        }
        for (var player : state.path("players")) {
            assertThat(player.hasNonNull("faction")).isFalse();
        }
    }

    private StringBuilder verifyFirstEra(List<Actor> players, UUID gameId) {
        var result = new StringBuilder();
        for (var seat : lineup.seats()) {
            verifySettlement(players.get(seat.seatIndex()), seat, gameId, result);
        }
        return result;
    }

    private void verifySettlement(Actor player, Lineup.Seat seat, UUID gameId, StringBuilder result) {
        var view = scenario.awaitPlayerStateBody(
                player,
                gameId,
                state -> state.path("eraNumber").asInt() == 2
                        && state.hasNonNull("pendingHandSelection")
                        && !state.path("myObjectiveEvaluations").isEmpty(),
                "first settlement at seat " + seat.seatIndex());
        checkVisibility(view);
        if (reservation != null) {
            reservation.verifyPrivacy(player, view);
            if (trace.reserves(seat)) {
                reservation.verifyOpening(scenario, player, gameId, result);
            }
        }
        var evaluations = view.path("myObjectiveEvaluations");
        assertThat(evaluations.size()).isOne();
        var evaluation = evaluations.get(0);
        assertThat(evaluation.path("playerId").asText())
                .isEqualTo(player.playerId().toString());
        assertThat(evaluation.path("eraNumber").asInt()).isOne();
        assertThat(evaluation.path("eventId").asText())
                .withFailMessage("Incorrect committed event for seat %d", seat.seatIndex())
                .isEqualTo(commitmentEvents.get(seat.playerId()));
        assertThat(evaluation.path("qualified").isBoolean()).isTrue();
        int expected = trace.expectedMarks(seat);
        assertThat(evaluation.path("qualified").asBoolean())
                .as("qualification for %s", seat.faction())
                .isEqualTo(expected == 1);
        int actual = view.path("myObjectiveMarks").asInt(-1);
        assertThat(actual).isEqualTo(expected);
        result.append(seat.seatIndex())
                .append('=')
                .append(expected)
                .append('/')
                .append(actual)
                .append(' ');
        var history =
                scenario.as(player).getScoreHistory(gameId).assertStatus(200).body();
        var eras = TemporalRiftScenario.ScoreHistory.from(history).eras();
        assertThat(eras).hasSize(1);
        assertThat(eras.getFirst().marks())
                .isEqualTo(lineup.seats().stream()
                        .map(s -> new TemporalRiftScenario.Mark(
                                s.playerId(), trace.expectedMarks(s), trace.expectedMarks(s)))
                        .toList());
    }

    private void configure(Actor operator, Actor participant) throws IOException {
        var root = Path.of("target", "lineups", lineup.name());
        var manifest = JSON.readTree(Files.readString(root.resolve("manifest.json")));
        assertThat(manifest.path("experiment").asText()).isEqualTo(lineup.name() + "-" + trace.mode());
        var rules = JSON.readTree(Files.readString(root.resolve("effective-rules.json")));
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
