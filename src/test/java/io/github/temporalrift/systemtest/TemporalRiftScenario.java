package io.github.temporalrift.systemtest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import tools.jackson.databind.JsonNode;

final class TemporalRiftScenario {

    private static final URI GAME_API = URI.create("http://localhost:18080/api/v1");
    private static final URI READ_API = URI.create("http://localhost:18082/api/v1");
    private static final Duration TRANSITION_TIMEOUT = Duration.ofSeconds(180);

    private final JsonHttpClient http = new JsonHttpClient();

    UUID startGame(List<Actor> players) {
        var host = as(players.getFirst());
        var lobby = host.createLobby().assertStatus(201).body();
        var lobbyId = UUID.fromString(lobby.path("lobbyId").asText());
        players.stream().skip(1).forEach(player -> as(player).joinLobby(lobbyId).assertStatus(200));
        var started = host.startGame(lobbyId).assertStatus(202).body();
        return UUID.fromString(started.path("gameId").asText());
    }

    int selectHand(Actor player, UUID gameId) {
        var state =
                awaitPlayerStateBody(player, gameId, view -> view.hasNonNull("pendingHandSelection"), "private deal");
        var offer = state.path("pendingHandSelection");
        var cards = offer.path("cards");
        int count = offer.path("requiredSelectionCount").asInt();
        assertThat(count).isBetween(4, Math.min(6, cards.size()));
        var ids = IntStream.range(0, count)
                .mapToObj(index ->
                        UUID.fromString(cards.get(index).path("cardInstanceId").asText()))
                .toList();
        as(player).selectHand(gameId, 1, ids).assertStatus(202);
        return count;
    }

    ActorActions as(Actor actor) {
        return new ActorActions(actor);
    }

    JsonHttpClient.Response createLobbyWithoutAuthentication(String playerName) {
        return http.post(gameUri("/lobbies"), null, Map.of("playerName", playerName));
    }

    PlayerState awaitPlayerState(Actor actor, UUID gameId, Predicate<PlayerState> expected, String description) {
        return eventually(
                () -> {
                    var response = as(actor).getPlayerState(gameId);
                    if (response.status() != 200) {
                        return Optional.<PlayerState>empty();
                    }
                    return Optional.of(PlayerState.from(response.body()));
                },
                expected,
                description);
    }

    // The whole response, for fields the PlayerState record does not parse and for checks on what it must not hold.
    JsonNode awaitPlayerStateBody(Actor actor, UUID gameId, Predicate<JsonNode> expected, String description) {
        return eventually(
                () -> {
                    var response = as(actor).getPlayerState(gameId);
                    return response.status() == 200 ? Optional.of(response.body()) : Optional.empty();
                },
                expected,
                description);
    }

    JsonNode awaitGameHistoryBody(Actor actor, UUID gameId, Predicate<JsonNode> expected, String description) {
        return eventually(
                () -> {
                    var response = as(actor).getGameHistory(gameId);
                    return response.status() == 200 ? Optional.of(response.body()) : Optional.empty();
                },
                expected,
                description);
    }

    ScoreBoard awaitScores(Actor actor, UUID gameId, Predicate<ScoreBoard> expected) {
        return awaitScores(actor, gameId, expected, "score publication");
    }

    ScoreBoard awaitScores(Actor actor, UUID gameId, Predicate<ScoreBoard> expected, String description) {
        return eventually(
                () -> {
                    var response = as(actor).getScores(gameId);
                    return response.status() == 200 ? Optional.of(ScoreBoard.from(response.body())) : Optional.empty();
                },
                expected,
                description);
    }

    GameHistory awaitGameHistory(Actor actor, UUID gameId, Predicate<GameHistory> expected, String description) {
        return eventually(
                () -> {
                    var response = as(actor).getGameHistory(gameId);
                    return response.status() == 200 ? Optional.of(GameHistory.from(response.body())) : Optional.empty();
                },
                expected,
                description);
    }

    ScoreHistory awaitScoreHistory(Actor actor, UUID gameId, Predicate<ScoreHistory> expected, String description) {
        return eventually(
                () -> {
                    var response = as(actor).getScoreHistory(gameId);
                    return response.status() == 200
                            ? Optional.of(ScoreHistory.from(response.body()))
                            : Optional.empty();
                },
                expected,
                description);
    }

    private static <T> T eventually(Supplier<Optional<T>> observation, Predicate<T> expected, String description) {
        var observed = new AtomicReference<T>();
        await().atMost(TRANSITION_TIMEOUT).pollInterval(Duration.ofMillis(200)).untilAsserted(() -> {
            var candidate = observation.get();
            assertThat(candidate).as(description).isPresent();
            assertThat(expected.test(candidate.orElseThrow())).as(description).isTrue();
            observed.set(candidate.orElseThrow());
        });
        return observed.get();
    }

    final class ActorActions {

        private final Actor actor;

        private ActorActions(Actor actor) {
            this.actor = actor;
        }

        JsonHttpClient.Response createLobby() {
            return http.post(gameUri("/lobbies"), actor, Map.of("playerName", actor.name()));
        }

        JsonHttpClient.Response joinLobby(UUID lobbyId) {
            return http.post(gameUri("/lobbies/" + lobbyId + "/join"), actor, Map.of("playerName", actor.name()));
        }

        JsonHttpClient.Response leaveLobby(UUID lobbyId) {
            return http.delete(gameUri("/lobbies/" + lobbyId + "/players/me"), actor);
        }

        JsonHttpClient.Response startGame(UUID lobbyId) {
            return http.post(gameUri("/lobbies/" + lobbyId + "/start"), actor, Map.of());
        }

        JsonHttpClient.Response getPlayerState(UUID gameId) {
            return http.get(readUri("/games/" + gameId + "/state"), actor);
        }

        JsonHttpClient.Response getScores(UUID gameId) {
            return http.get(gameUri("/games/" + gameId + "/scores"), actor);
        }

        JsonHttpClient.Response getGameHistory(UUID gameId) {
            return http.get(readUri("/games/" + gameId + "/history"), actor);
        }

        // Public marks for every original seat, including after the faction reveal.
        JsonHttpClient.Response getScoreHistory(UUID gameId) {
            return http.get(gameUri("/games/" + gameId + "/scores/history"), actor);
        }

        // The Activist's public Rally declaration, accepted only inside the declaration window before Round 1.
        JsonHttpClient.Response declareRally(UUID gameId, int eraNumber, UUID targetEventId, UUID targetOutcomeId) {
            var body = new LinkedHashMap<String, Object>();
            body.put("specialAction", "RALLY");
            body.put("targetEventId", targetEventId);
            body.put("targetOutcomeId", targetOutcomeId);
            return http.post(gameUri("/games/" + gameId + "/eras/" + eraNumber + "/declarations"), actor, body);
        }

        JsonHttpClient.Response playCard(
                UUID gameId,
                int eraNumber,
                int roundNumber,
                Card card,
                UUID targetEventId,
                UUID sourceOutcomeId,
                UUID targetOutcomeId) {
            var body = new LinkedHashMap<String, Object>();
            body.put("cardInstanceId", card.cardInstanceId());
            body.put("targetEventId", targetEventId);
            if (sourceOutcomeId != null) {
                body.put("sourceOutcomeId", sourceOutcomeId);
            }
            body.put("targetOutcomeId", targetOutcomeId);
            return submitPlan(gameId, eraNumber, roundNumber, Map.of("planId", UUID.randomUUID(), "card", body));
        }

        JsonHttpClient.Response playCardTargetingPlayer(
                UUID gameId, int eraNumber, int roundNumber, Card card, UUID targetPlayerId) {
            var body = new LinkedHashMap<String, Object>();
            body.put("cardInstanceId", card.cardInstanceId());
            body.put("targetPlayerId", targetPlayerId);
            return submitPlan(gameId, eraNumber, roundNumber, Map.of("planId", UUID.randomUUID(), "card", body));
        }

        // These scenarios counter a card play for each named opponent.
        JsonHttpClient.Response playCardTargetingPlayers(
                UUID gameId, int eraNumber, int roundNumber, Card card, List<UUID> targetPlayerIds) {
            var body = new LinkedHashMap<String, Object>();
            body.put("cardInstanceId", card.cardInstanceId());
            body.put(
                    "nullifyTargets",
                    targetPlayerIds.stream()
                            .map(id -> Map.of("playerId", id, "slot", "CARD"))
                            .toList());
            return submitPlan(gameId, eraNumber, roundNumber, Map.of("planId", UUID.randomUUID(), "card", body));
        }

        // DECOY carries no target, only the card category the round summary shows for it.
        JsonHttpClient.Response playDecoy(
                UUID gameId, int eraNumber, int roundNumber, Card card, String disguiseCategory) {
            var body = new LinkedHashMap<String, Object>();
            body.put("cardInstanceId", card.cardInstanceId());
            body.put("disguiseCategory", disguiseCategory);
            return submitPlan(gameId, eraNumber, roundNumber, Map.of("planId", UUID.randomUUID(), "card", body));
        }

        // List-mode target transport: SCAN is the only card type that uses it, one to three distinct event
        // ids, and cannot carry any scalar/player/outcome field.
        JsonHttpClient.Response playCardTargetingEvents(
                UUID gameId, int eraNumber, int roundNumber, Card card, List<UUID> targetEventIds) {
            var body = new LinkedHashMap<String, Object>();
            body.put("cardInstanceId", card.cardInstanceId());
            body.put("targetEventIds", targetEventIds);
            return submitPlan(gameId, eraNumber, roundNumber, Map.of("planId", UUID.randomUUID(), "card", body));
        }

        JsonHttpClient.Response lockPlan(UUID gameId, int eraNumber, int roundNumber, UUID planId) {
            return submitPlan(gameId, eraNumber, roundNumber, Map.of("planId", planId));
        }

        JsonHttpClient.Response submitPlan(UUID gameId, int eraNumber, int roundNumber, Map<String, Object> plan) {
            return http.post(gameUri(roundPath(gameId, eraNumber, roundNumber) + "/plan"), actor, plan);
        }

        JsonHttpClient.Response resolveParadox(UUID gameId, int era, Map<String, Object> choice) {
            return http.post(
                    gameUri("/games/" + gameId + "/eras/" + era + "/paradox-resolution/actions"), actor, choice);
        }

        JsonHttpClient.Response selectHand(UUID gameId, int eraNumber, List<UUID> keptCardInstanceIds) {
            var body = new LinkedHashMap<String, Object>();
            body.put("keptCardInstanceIds", keptCardInstanceIds);
            return http.post(gameUri("/games/" + gameId + "/eras/" + eraNumber + "/hand-selection"), actor, body);
        }

        JsonHttpClient.Response playSpecial(
                UUID gameId,
                int eraNumber,
                int roundNumber,
                String specialAction,
                UUID targetEventId,
                UUID targetOutcomeId) {
            var body = new LinkedHashMap<String, Object>();
            body.put("specialAction", specialAction);
            body.put("targetEventId", targetEventId);
            body.put("targetOutcomeId", targetOutcomeId);
            return submitPlan(gameId, eraNumber, roundNumber, Map.of("planId", UUID.randomUUID(), "special", body));
        }

        // Negative contract probe only. No playable scenario should use this route.
        JsonHttpClient.Response submitRetiredAction(UUID gameId) {
            return http.post(
                    gameUri(roundPath(gameId, 1, 1) + "/actions"),
                    actor,
                    Map.of("actionType", "SPECIAL", "specialAction", "OBSCURE"));
        }

        JsonHttpClient.Response playSpecialTargetingPlayer(
                UUID gameId, int eraNumber, int roundNumber, String specialAction, UUID targetPlayerId) {
            var body = new LinkedHashMap<String, Object>();
            body.put("specialAction", specialAction);
            body.put("targetPlayerId", targetPlayerId);
            return submitPlan(gameId, eraNumber, roundNumber, Map.of("planId", UUID.randomUUID(), "special", body));
        }
    }

    // `hand` is the confirmed playable hand and `pendingHand` the unresolved deal — they are
    // separate fields in the contract, not two states of one field. HandDealt fills only
    // pendingHandSelection; myHand stays empty until HandSelected resolves the choice.
    record PlayerState(
            UUID gameId,
            int eraNumber,
            String phase,
            String myFaction,
            List<Card> hand,
            List<Card> pendingHand,
            int requiredSelectionCount,
            int myObjectiveMarks,
            List<ActiveEvent> activeEvents,
            List<PlayerView> players,
            List<UUID> readyPlayerIds,
            List<RevealedIntel> revealedIntel) {

        static PlayerState from(JsonNode body) {
            return new PlayerState(
                    uuid(body, "gameId"),
                    body.path("eraNumber").asInt(),
                    body.path("phase").asText(),
                    nullableText(body.get("myFaction")),
                    stream(body.path("myHand")).map(Card::from).toList(),
                    stream(body.path("pendingHandSelection").path("cards"))
                            .map(Card::fromDealt)
                            .toList(),
                    body.path("pendingHandSelection")
                            .path("requiredSelectionCount")
                            .asInt(),
                    requiredMarks(body, "myObjectiveMarks"),
                    stream(body.path("activeEvents")).map(ActiveEvent::from).toList(),
                    stream(body.path("players")).map(PlayerView::from).toList(),
                    stream(body.path("readyPlayerIds"))
                            .map(JsonNode::asText)
                            .map(UUID::fromString)
                            .toList(),
                    stream(body.path("myRevealedIntel"))
                            .filter(node ->
                                    "PROBABILITY".equals(node.path("kind").asText()))
                            .map(RevealedIntel::from)
                            .toList());
        }

        boolean hasPendingOffer() {
            return requiredSelectionCount >= 4
                    && requiredSelectionCount <= 6
                    && pendingHand.size() >= requiredSelectionCount;
        }

        Optional<RevealedIntel> probabilityIntelFor(UUID eventId) {
            return revealedIntel.stream()
                    .filter(entry -> entry.eventId().equals(eventId))
                    .findFirst();
        }
    }

    // Only the PROBABILITY kind (Scan) is parsed here -- INFLUENCE (Trace) and HAND_CARD (Intercept) entries
    // are out of this harness's scope and are filtered out by PlayerState.from before construction.
    record RevealedIntel(int observedInRound, UUID eventId, List<RevealedOutcomeProbability> outcomes) {

        static RevealedIntel from(JsonNode body) {
            return new RevealedIntel(
                    body.path("observedInRound").asInt(),
                    uuid(body, "eventId"),
                    stream(body.path("outcomes"))
                            .map(RevealedOutcomeProbability::from)
                            .toList());
        }
    }

    record RevealedOutcomeProbability(UUID outcomeId, int probability, boolean isAnnihilated, boolean isSealed) {

        static RevealedOutcomeProbability from(JsonNode body) {
            return new RevealedOutcomeProbability(
                    uuid(body, "outcomeId"),
                    body.path("probability").asInt(),
                    body.path("isAnnihilated").asBoolean(),
                    body.path("isSealed").asBoolean());
        }
    }

    record Card(UUID cardInstanceId, String cardType, String grade, boolean isPlayableThisRound) {

        // `HandCard` (myHand): isPlayableThisRound is a required field per projection.yml.
        static Card from(JsonNode body) {
            return new Card(
                    uuid(body, "cardInstanceId"),
                    body.path("cardType").asText(),
                    nullableText(body.get("grade")),
                    requiredBoolean(body, "isPlayableThisRound"));
        }

        // `DealtHandCard` (pendingHandSelection.cards): a distinct wire shape with no isPlayableThisRound
        // field at all (round eligibility isn't meaningful before a hand is even selected) — carries
        // `dealSlot` instead. False here is an inert placeholder never read for pending cards.
        static Card fromDealt(JsonNode body) {
            return new Card(
                    uuid(body, "cardInstanceId"),
                    body.path("cardType").asText(),
                    nullableText(body.get("grade")),
                    false);
        }
    }

    record ActiveEvent(UUID eventId, List<UUID> outcomeIds, Optional<UUID> trailingOutcome) {

        static ActiveEvent from(JsonNode body) {
            var eligible = stream(body.path("outcomes"))
                    .filter(outcome -> outcome.path("openingEligible").asBoolean()
                            && outcome.path("openingWeight").isInt())
                    .toList();
            int leader = eligible.stream()
                    .mapToInt(outcome -> outcome.path("openingWeight").asInt())
                    .max()
                    .orElse(0);
            var trailing = eligible.stream()
                    .filter(outcome -> outcome.path("openingWeight").asInt() < leader)
                    .map(outcome -> uuid(outcome, "outcomeId"))
                    .findFirst();
            return new ActiveEvent(
                    uuid(body, "eventId"),
                    stream(body.path("outcomes"))
                            .map(outcome -> uuid(outcome, "outcomeId"))
                            .toList(),
                    trailing);
        }
    }

    record PlayerView(UUID playerId, int objectiveMarks, String faction) {

        static PlayerView from(JsonNode body) {
            return new PlayerView(
                    uuid(body, "playerId"), requiredMarks(body, "objectiveMarks"), nullableText(body.get("faction")));
        }
    }

    // `faction` is null on every entry until FactionRevealed fires at game end.
    record ScoreBoard(int eraNumber, List<PlayerScoreEntry> scores) {

        static ScoreBoard from(JsonNode body) {
            return new ScoreBoard(
                    body.path("eraNumber").asInt(),
                    stream(body.path("scores")).map(PlayerScoreEntry::from).toList());
        }

        Optional<PlayerScoreEntry> forPlayer(UUID playerId) {
            return scores.stream()
                    .filter(entry -> entry.playerId().equals(playerId))
                    .findFirst();
        }
    }

    record PlayerScoreEntry(UUID playerId, int objectiveMarks, String faction) {
        static PlayerScoreEntry from(JsonNode body) {
            return new PlayerScoreEntry(
                    uuid(body, "playerId"), requiredMarks(body, "objectiveMarks"), nullableText(body.get("faction")));
        }
    }

    record ScoreHistory(List<EraMarks> eras) {
        static ScoreHistory from(JsonNode body) {
            assertThat(body.propertyNames()).containsExactlyInAnyOrder("gameId", "objectiveMarkHistory");
            return new ScoreHistory(stream(body.path("objectiveMarkHistory"))
                    .map(EraMarks::from)
                    .toList());
        }
    }

    record EraMarks(int eraNumber, List<Mark> marks) {
        static EraMarks from(JsonNode era) {
            assertThat(era.propertyNames()).containsExactlyInAnyOrder("eraNumber", "marks");
            return new EraMarks(
                    era.path("eraNumber").asInt(),
                    stream(era.path("marks")).map(Mark::from).toList());
        }
    }

    record Mark(UUID playerId, int delta, int total) {
        static Mark from(JsonNode mark) {
            assertThat(mark.propertyNames()).containsExactlyInAnyOrder("playerId", "delta", "total");
            return new Mark(uuid(mark, "playerId"), requiredMarks(mark, "delta"), requiredMarks(mark, "total"));
        }
    }

    record GameHistory(UUID gameId, List<EraHistory> eras) {

        static GameHistory from(JsonNode body) {
            return new GameHistory(
                    uuid(body, "gameId"),
                    stream(body.path("eras")).map(EraHistory::from).toList());
        }

        Optional<EraHistory> era(int eraNumber) {
            return eras.stream().filter(era -> era.eraNumber() == eraNumber).findFirst();
        }
    }

    // `cascadedEvents` is omitted by the API entirely when `paradoxesCascaded` is zero (projection.yml),
    // so reading it via the missing-node-safe `stream(...)` helper -- rather than requiring the field --
    // is what makes this record usable for both cascaded and non-cascaded eras.
    record EraHistory(
            int eraNumber,
            List<DealtCard> myHand,
            List<ResolvedOutcome> outcomes,
            int paradoxesCascaded,
            List<CascadedEvent> cascadedEvents) {

        static EraHistory from(JsonNode body) {
            return new EraHistory(
                    body.path("eraNumber").asInt(),
                    stream(body.path("myHand")).map(DealtCard::from).toList(),
                    stream(body.path("outcomes")).map(ResolvedOutcome::from).toList(),
                    body.path("paradoxesCascaded").asInt(),
                    stream(body.path("cascadedEvents")).map(CascadedEvent::from).toList());
        }
    }

    record ResolvedOutcome(UUID eventId, String title, UUID winningOutcomeId, String winningOutcomeDescription) {
        static ResolvedOutcome from(JsonNode body) {
            return new ResolvedOutcome(
                    uuid(body, "eventId"),
                    body.path("title").asText(),
                    uuid(body, "winningOutcomeId"),
                    body.path("winningOutcomeDescription").asText());
        }
    }

    record CascadedEvent(UUID eventId, String title) {
        static CascadedEvent from(JsonNode body) {
            return new CascadedEvent(uuid(body, "eventId"), body.path("title").asText());
        }
    }

    record DealtCard(UUID cardInstanceId, String cardType) {

        static DealtCard from(JsonNode body) {
            return new DealtCard(
                    uuid(body, "cardInstanceId"), body.path("cardType").asText());
        }
    }

    private static URI gameUri(String path) {
        return GAME_API.resolve(GAME_API.getPath() + path);
    }

    private static URI readUri(String path) {
        return READ_API.resolve(READ_API.getPath() + path);
    }

    private static String roundPath(UUID gameId, int eraNumber, int roundNumber) {
        return "/games/" + gameId + "/eras/" + eraNumber + "/rounds/" + roundNumber;
    }

    private static UUID uuid(JsonNode node, String field) {
        return UUID.fromString(node.path(field).asText());
    }

    private static String nullableText(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode() ? null : node.asText();
    }

    private static int requiredMarks(JsonNode node, String field) {
        var marks = node.path(field);
        if (!marks.isInt() || marks.asInt() < 0) {
            throw new AssertionError("Missing or invalid objective marks in " + field);
        }
        return marks.asInt();
    }

    private static boolean requiredBoolean(JsonNode node, String field) {
        var value = node.path(field);
        if (!value.isBoolean()) {
            throw new AssertionError("Missing or non-boolean required field: " + field);
        }
        return value.booleanValue();
    }

    private static Stream<JsonNode> stream(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false);
    }
}
