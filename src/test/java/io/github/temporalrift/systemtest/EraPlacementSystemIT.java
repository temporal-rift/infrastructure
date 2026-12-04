package io.github.temporalrift.systemtest;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import io.github.temporalrift.systemtest.TemporalRiftScenario.ActiveEvent;
import io.github.temporalrift.systemtest.TemporalRiftScenario.Card;
import io.github.temporalrift.systemtest.TemporalRiftScenario.PlayerState;

/**
 * Plays one five-seat game on the placement-e2e stack, whose Config Server profile places every era, turns normal
 * victory off and lets armed Tapestry block an Annihilate of the chain's pending outcome. Its Thread shift raises
 * the threaded outcome to a ceiling of 100, so every link the Weaver opens confirms and the scenario never depends
 * on the draw.
 *
 * <p>The Weaver Threads in every era, so the chain holds two confirmed links when the last era opens. There the
 * Weaver Threads again, then arms Tapestry in Round 2 while the Eraser Annihilates the pending outcome in the same
 * round: timeline-service arms a same-round Tapestry before it applies Annihilates.
 */
class EraPlacementSystemIT {

    // Matches application-e2e-placement.yml: three eras, the last one long enough for a chain of two.
    private static final int MAX_ERAS = 3;
    // The served default awards, kept by the e2e-placement profile.
    private static final List<Integer> AWARDS = List.of(2, 1);
    // Matches application-e2e-placement.yml's probability ceiling, which a Thread reaches.
    private static final int CEILING = 100;
    // Every match-point denominator divides 60, so sums and comparisons stay exact in sixtieths.
    private static final int SIXTIETHS = 60;
    private static final String BLOCKED = "BLOCKED_BY_CHAIN_PROTECTION";

    private final TemporalRiftScenario scenario = new TemporalRiftScenario();

    @Test
    void eraPlacementStandingsAndABlockedAnnihilateReachThePlayers() {
        var players = Stream.of("Host", "Player two", "Player three", "Player four", "Player five")
                .map(Actor::named)
                .toList();
        try (var factProbe = new KafkaEventProbe()) {
            var gameId = startGame(players);
            Map<String, Actor> byFaction = Map.of();
            ProtectedLink protectedLink = null;
            for (var eraNumber = 1; eraNumber <= MAX_ERAS; eraNumber++) {
                selectAnyHand(gameId, players, eraNumber);
                var states = awaitRoundOne(gameId, players, eraNumber);
                if (eraNumber == 1) {
                    byFaction = states.entrySet().stream()
                            .collect(Collectors.toMap(entry -> entry.getValue().myFaction(), Map.Entry::getKey));
                    assertThat(byFaction.keySet())
                            .as("five seats seat every faction")
                            .containsExactlyInAnyOrder("ERASERS", "PROPHETS", "REVISIONISTS", "WEAVERS", "ACTIVISTS");
                }
                var weaver = byFaction.get("WEAVERS");
                var event = states.get(weaver).activeEvents().getFirst();
                var outcomeId = event.outcomeIds().getFirst();
                scenario.as(weaver)
                        .playSpecial(gameId, eraNumber, 1, "THREAD", event.eventId(), outcomeId)
                        .assertStatus(202);
                if (eraNumber == 2) {
                    // After the Thread, so reading era 1's results never costs the Weaver its Round 1.
                    verifyEraOneStandings(gameId, players);
                }
                if (eraNumber == MAX_ERAS) {
                    protectedLink = new ProtectedLink(eraNumber, event, outcomeId);
                    blockTheAnnihilate(gameId, players, weaver, byFaction.get("ERASERS"), protectedLink);
                }
            }
            verifyGameEndRanksByMatchPoints(gameId, players);
            verifyTheTargetStayedEligible(gameId, factProbe, byFaction.get("ERASERS"), protectedLink);
        }
    }

    private record ProtectedLink(int eraNumber, ActiveEvent event, UUID outcomeId) {}

    private UUID startGame(List<Actor> players) {
        var host = players.getFirst();
        var created = scenario.as(host).createLobby().assertStatus(201);
        var lobbyId = UUID.fromString(created.body().path("lobbyId").asText());
        for (var joiner : players.subList(1, players.size())) {
            scenario.as(joiner).joinLobby(lobbyId).assertStatus(200);
        }
        var started = scenario.as(host).startGame(lobbyId).assertStatus(202);
        return UUID.fromString(started.body().path("gameId").asText());
    }

    // Round 1 opens only once every seat has selected, so every offer is awaited before any selection is checked.
    private void selectAnyHand(UUID gameId, List<Actor> players, int eraNumber) {
        var offers = new LinkedHashMap<Actor, PlayerState>();
        for (var player : players) {
            offers.put(
                    player,
                    scenario.awaitPlayerState(
                            player,
                            gameId,
                            candidate -> candidate.eraNumber() == eraNumber
                                    && candidate.pendingHand().size() == 7,
                            player.name() + " receives the era-" + eraNumber + " deal"));
        }
        offers.forEach((player, offer) -> scenario.as(player)
                .selectHand(
                        gameId,
                        eraNumber,
                        offer.pendingHand().stream()
                                .limit(5)
                                .map(Card::cardInstanceId)
                                .toList())
                .assertStatus(202));
    }

    private Map<Actor, PlayerState> awaitRoundOne(UUID gameId, List<Actor> players, int eraNumber) {
        var states = new LinkedHashMap<Actor, PlayerState>();
        for (var player : players) {
            states.put(
                    player,
                    scenario.awaitPlayerState(
                            player,
                            gameId,
                            candidate -> candidate.eraNumber() == eraNumber
                                    && "ACTION_ROUND_1".equals(candidate.phase())
                                    && candidate.myFaction() != null
                                    && !candidate.activeEvents().isEmpty(),
                            player.name() + " reaches era " + eraNumber + " round 1"));
        }
        return states;
    }

    // Era 1 is placed once era 2's deal arrives: every seat carries match points, and the era's standings name every
    // seat and hand out exactly the awards of the places its eligible seats occupy.
    private void verifyEraOneStandings(UUID gameId, List<Actor> players) {
        var playerIds = players.stream().map(Actor::playerId).collect(Collectors.toSet());
        var viewer = players.getFirst();
        var history = scenario.awaitGameHistoryBody(
                viewer,
                gameId,
                body -> standings(body, 1).size() == players.size(),
                "era 1's standings in the game history");
        var standings = standings(history, 1);
        assertThat(standings.stream().map(entry -> uuid(entry, "playerId")).collect(Collectors.toSet()))
                .as("era 1's standings name every seat")
                .isEqualTo(playerIds);
        var awardByPlayer = expectedAwards(standings);
        assertThat(standings.stream()
                        .collect(Collectors.toMap(
                                entry -> uuid(entry, "playerId"), entry -> sixtieths(entry.path("eraAward")))))
                .as("era 1 gives each seat the award of its place, ties sharing, ineligible seats nothing")
                .isEqualTo(awardByPlayer);

        // Awaited rather than read once: the state shows 0 match points until read-service applies era 1's standings.
        for (var player : players) {
            scenario.awaitPlayerStateBody(
                    player,
                    gameId,
                    body -> body.path("eraNumber").asInt() == 2
                            && stream(body.path("players")).allMatch(view -> view.has("matchPoints"))
                            && matchPointsBySeat(body).equals(awardByPlayer),
                    player.name() + " sees each seat's match points equal its era 1 award");
        }
    }

    private static Map<UUID, Integer> matchPointsBySeat(JsonNode state) {
        return stream(state.path("players"))
                .collect(Collectors.toMap(view -> uuid(view, "playerId"), view -> sixtieths(view.path("matchPoints"))));
    }

    // Round 2: the Weaver arms Tapestry while the Eraser Annihilates the pending outcome. Round 3 leaves the era
    // open, so the caller-only notice and the still-pending link are read before the era closes.
    private void blockTheAnnihilate(UUID gameId, List<Actor> players, Actor weaver, Actor eraser, ProtectedLink link) {
        var eraNumber = link.eraNumber();
        for (var player : List.of(weaver, eraser)) {
            scenario.awaitPlayerState(
                    player,
                    gameId,
                    candidate -> candidate.eraNumber() == eraNumber && "ACTION_ROUND_2".equals(candidate.phase()),
                    player.name() + " reaches era " + eraNumber + " round 2");
        }
        scenario.as(weaver)
                .playUntargetedSpecial(gameId, eraNumber, 2, "TAPESTRY")
                .assertStatus(202);
        scenario.as(eraser)
                .playSpecial(gameId, eraNumber, 2, "ANNIHILATE", link.event().eventId(), link.outcomeId())
                .assertStatus(202);

        var eraserState = scenario.awaitPlayerStateBody(
                eraser,
                gameId,
                body -> body.path("eraNumber").asInt() == eraNumber
                        && "ACTION_ROUND_3".equals(body.path("phase").asText())
                        && stream(body.path("mySubmissions")).anyMatch(EraPlacementSystemIT::isBlockedAnnihilate),
                "the Eraser sees its Annihilate blocked by chain protection");
        assertThat(stream(eraserState.path("mySubmissions"))
                        .filter(EraPlacementSystemIT::isBlockedAnnihilate)
                        .toList())
                .as("only the Eraser's own Round 2 Annihilate carries the blocked effect")
                .singleElement()
                .satisfies(
                        entry -> assertThat(entry.path("roundNumber").asInt()).isEqualTo(2));
        var chain = eraserState.path("chain");
        assertThat(chain.path("length").asInt())
                .as("the chain keeps its two confirmed links")
                .isEqualTo(2);
        assertThat(chain.path("pendingLink").path("outcomeId").asText())
                .as("the protected link stays pending")
                .isEqualTo(link.outcomeId().toString());

        for (var player : players) {
            if (player.equals(eraser)) {
                continue;
            }
            // Round 3 of this era is the public marker that Round 2, and with it the blocked Annihilate, has been
            // applied. Every caller's view is served from the same projection the Eraser's notice was read from.
            var peerState = scenario.awaitPlayerStateBody(
                    player,
                    gameId,
                    body -> body.path("eraNumber").asInt() == eraNumber
                            && "ACTION_ROUND_3".equals(body.path("phase").asText()),
                    player.name() + " reaches era " + eraNumber + " round 3");
            assertThat(peerState.toString())
                    .as("%s's response never carries the Eraser's blocked notice", player.name())
                    .doesNotContain(BLOCKED);
        }
    }

    private static boolean isBlockedAnnihilate(JsonNode submission) {
        return "ACTION".equals(submission.path("window").asText())
                && "ANNIHILATE".equals(submission.path("specialAction").asText())
                && BLOCKED.equals(submission.path("effect").asText());
    }

    // Normal victory is off, so the game plays its three eras. The final scores carry match points, and the winners
    // hold the highest.
    private void verifyGameEndRanksByMatchPoints(UUID gameId, List<Actor> players) {
        JsonNode ended = null;
        for (var player : players) {
            ended = scenario.awaitPlayerStateBody(
                    player,
                    gameId,
                    body -> "GAME_ENDED".equals(body.path("phase").asText()),
                    player.name() + " reaches GAME_ENDED");
        }
        var result = ended.path("result");
        var finalScores = stream(result.path("finalScores")).toList();
        assertThat(finalScores).as("a final score for every seat").hasSize(players.size());
        assertThat(finalScores)
                .as("every final score carries match points")
                .allSatisfy(score -> assertThat(score.has("matchPoints")).isTrue());
        var matchPoints = finalScores.stream()
                .collect(Collectors.toMap(
                        score -> uuid(score, "playerId"), score -> sixtieths(score.path("matchPoints"))));
        var history = scenario.awaitGameHistoryBody(
                players.getFirst(),
                gameId,
                body -> IntStream.rangeClosed(1, MAX_ERAS)
                        .allMatch(era -> standings(body, era).size() == players.size()),
                "every era's standings in the game history");
        var earned = new HashMap<UUID, Integer>();
        for (var era = 1; era <= MAX_ERAS; era++) {
            var standings = standings(history, era);
            var expected = expectedAwards(standings);
            var awarded = standings.stream()
                    .collect(Collectors.toMap(
                            entry -> uuid(entry, "playerId"), entry -> sixtieths(entry.path("eraAward"))));
            assertThat(awarded)
                    .as("era %d gives each seat the award of its place", era)
                    .isEqualTo(expected);
            expected.forEach((playerId, award) -> earned.merge(playerId, award, Integer::sum));
        }
        assertThat(matchPoints)
                .as("each seat's final match points add up its era awards")
                .isEqualTo(earned);
        var highest =
                matchPoints.values().stream().mapToInt(Integer::intValue).max().orElseThrow();
        var winners = stream(result.path("winners"))
                .map(winner -> uuid(winner, "playerId"))
                .toList();
        assertThat(winners).as("the game names its winners").isNotEmpty();
        assertThat(winners)
                .as("every winner holds the highest match points")
                .allSatisfy(winner -> assertThat(matchPoints).containsEntry(winner, highest));
    }

    // Timeline's own facts: the Annihilate erased nothing, and the protected outcome kept the ceiling the Thread gave
    // it and won its event.
    private void verifyTheTargetStayedEligible(
            UUID gameId, KafkaEventProbe factProbe, Actor eraser, ProtectedLink link) {
        var facts = factProbe.drainFacts(
                gameId, Set.of("AnnihilationResolved", "OutcomeApplied"), Duration.ofSeconds(5), Duration.ofMinutes(2));
        var annihilation = facts.getOrDefault("AnnihilationResolved", List.of()).stream()
                .filter(fact -> fact.path("eraNumber").asInt() == link.eraNumber()
                        && link.outcomeId()
                                .toString()
                                .equals(fact.path("targetOutcomeId").asText()))
                .toList();
        assertThat(annihilation)
                .as("one AnnihilationResolved for the protected outcome")
                .singleElement()
                .satisfies(fact -> {
                    assertThat(fact.path("annihilatingPlayerId").asText())
                            .isEqualTo(eraser.playerId().toString());
                    assertThat(fact.path("blockedByChainProtection").asBoolean())
                            .isTrue();
                    assertThat(fact.path("erased").asBoolean()).isFalse();
                });
        var outcome = facts.getOrDefault("OutcomeApplied", List.of()).stream()
                .filter(fact -> link.event()
                        .eventId()
                        .toString()
                        .equals(fact.path("eventId").asText()))
                .toList();
        assertThat(outcome).as("the protected event resolved").singleElement().satisfies(fact -> {
            assertThat(fact.path("winningOutcomeId").asText())
                    .isEqualTo(link.outcomeId().toString());
            assertThat(stream(fact.path("finalProbabilities"))
                            .filter(state -> link.outcomeId()
                                    .toString()
                                    .equals(state.path("outcomeId").asText()))
                            .map(state -> state.path("probability").asInt())
                            .toList())
                    .as("the protected outcome keeps the probability the Thread gave it")
                    .containsExactly(CEILING);
        });
    }

    /**
     * The award each seat should get from one era's scores, in sixtieths: seats that scored at least 1 rank by era
     * score, tied seats share the mean of the awards of the places they occupy, a place past the awards is worth 0,
     * and every other seat gets 0.
     */
    private static Map<UUID, Integer> expectedAwards(List<JsonNode> standings) {
        var ranked = standings.stream()
                .filter(entry -> entry.path("eraScore").asInt() >= 1)
                .sorted(Comparator.comparingInt(
                                (JsonNode entry) -> entry.path("eraScore").asInt())
                        .reversed())
                .toList();
        var awards = new HashMap<UUID, Integer>();
        standings.forEach(entry -> awards.put(uuid(entry, "playerId"), 0));
        var place = 0;
        while (place < ranked.size()) {
            var eraScore = ranked.get(place).path("eraScore").asInt();
            var tiedUntil = place;
            while (tiedUntil < ranked.size()
                    && ranked.get(tiedUntil).path("eraScore").asInt() == eraScore) {
                tiedUntil++;
            }
            var placesTotal = 0;
            for (var occupied = place; occupied < tiedUntil; occupied++) {
                placesTotal += occupied < AWARDS.size() ? AWARDS.get(occupied) * SIXTIETHS : 0;
            }
            // Exact: at most five seats tie, and 60 divides by every count from 1 to 5.
            var shared = placesTotal / (tiedUntil - place);
            for (var tied = place; tied < tiedUntil; tied++) {
                awards.put(uuid(ranked.get(tied), "playerId"), shared);
            }
            place = tiedUntil;
        }
        return awards;
    }

    private static List<JsonNode> standings(JsonNode history, int eraNumber) {
        return stream(history.path("eras"))
                .filter(era -> era.path("eraNumber").asInt() == eraNumber)
                .flatMap(era -> stream(era.path("standings")))
                .toList();
    }

    private static int sixtieths(JsonNode matchPoints) {
        int denominator = matchPoints.path("denominator").asInt();
        assertThat(denominator).as("a match-point denominator dividing 60").isPositive();
        assertThat(SIXTIETHS % denominator)
                .as("a match-point denominator dividing 60")
                .isZero();
        return matchPoints.path("numerator").asInt() * (SIXTIETHS / denominator);
    }

    private static UUID uuid(JsonNode node, String field) {
        return UUID.fromString(node.path(field).asText());
    }

    private static Stream<JsonNode> stream(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false);
    }
}
