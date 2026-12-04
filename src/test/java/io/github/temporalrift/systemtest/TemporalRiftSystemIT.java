package io.github.temporalrift.systemtest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestWatcher;
import tools.jackson.databind.JsonNode;

import io.github.temporalrift.systemtest.TemporalRiftScenario.ActiveEvent;
import io.github.temporalrift.systemtest.TemporalRiftScenario.Card;
import io.github.temporalrift.systemtest.TemporalRiftScenario.PlayerState;
import io.github.temporalrift.systemtest.TemporalRiftScenario.PlayerView;
import io.github.temporalrift.systemtest.TemporalRiftScenario.RevealedIntel;
import io.github.temporalrift.systemtest.TemporalRiftScenario.ScoreBoard;

class TemporalRiftSystemIT {

    private static final URI GAME_HEALTH_URI = URI.create("http://localhost:18080/actuator/health");
    private static final URI VICTORIALOGS_TRACE_QUERY_URI =
            victoriaLogsQueryUri("* | unpack_json | traceId:* | spanId:* | limit 1");
    private static final List<String> CENTRALIZED_LOG_SERVICE_TAGS =
            List.of("game-service", "timeline-service", "read-service");
    private static final URI KAFKA_EXPORTER_METRICS_URI = URI.create("http://localhost:19308/metrics");
    private static final String ZIPKIN_TRACES_BASE_URL = "http://localhost:19411/zipkin/api/v2/traces";
    private static final Set<String> TRACE_CONTINUITY_SERVICE_NAMES =
            Set.of("game-service", "timeline-service", "read-service");

    // Player-targeting cards carry only player targets (no event/outcome fields) per action.yml's oneOf
    // constraint: NULLIFY a grade-sized targetPlayerIds list, the others a single targetPlayerId. JAM is both
    // player-targeting and round-three-ineligible; isPlayableThisRound already reflects that, so filtering on
    // it handles the overlap without special-casing JAM here.
    private static final Set<String> PLAYER_TARGETING_CARD_TYPES =
            Set.of("NULLIFY", "REDIRECT", "AMPLIFY", "JAM", "INTERCEPT");
    // DECOY carries no target at all, only the disguise category the public round summary shows.
    private static final String DECOY = "DECOY";
    private static final String DECOY_DISGUISE = "PROBABILITY_SHIFTER";
    // SCAN carries a list of targetEventIds (action.yml's oneOf constraint), not the single
    // targetEventId/outcome fields every other event-targeting card uses -- generic single-event-target
    // helpers must exclude it rather than submit the wrong request shape.
    private static final Set<String> MULTI_TARGET_CARD_TYPES = Set.of("SCAN");
    private static final Set<String> TWO_OUTCOME_CARD_TYPES = Set.of("SWING", "COLLIDE");
    private static final Set<String> ROUND_ONE_INELIGIBLE_TYPES = Set.of("TRACE");
    private static final Set<String> ROUND_THREE_INELIGIBLE_TYPES = Set.of("JAM", "SCAN", "INTERCEPT");
    // `mySpecialActions` (which would give this per-player, live, without a faction lookup) is not yet
    // implemented in read-service — its own ProjectionRestMapper explicitly leaves it unset ("deferred to a
    // later slice"), and projection.yml documents the same. Until it's real, faction-to-special ownership has
    // no live equivalent to read instead, so it stays a hardcoded fact here, unlike round-eligibility (which
    // isPlayableThisRound already exposes live per-card). Only Weavers and Activists own no once-per-era-
    // budgeted special — with three distinct factions drawn from five for a three-player game, at least one
    // player is always assigned one of these three factions. The scenario plays the special in Round 1, so the
    // Erasers' entry is Corrupt: their Annihilate is rejected before the served annihilate-earliest-round (2).
    private static final Map<String, String> BUDGETED_SPECIAL_BY_FACTION =
            Map.of("ERASERS", "CORRUPT", "PROPHETS", "SEAL", "REVISIONISTS", "MIMIC");
    // Corrupt names an opponent; every other budgeted special names an event outcome.
    private static final String CORRUPT = "CORRUPT";

    // Matches the Config Server E2E profile's game.rules.max-eras: enough eras to reach a terminal state
    // (win, collapse, or stabilization) without playing out all five production eras of real combat.
    private static final int E2E_MAX_ERAS = 2;

    private final TemporalRiftScenario scenario = new TemporalRiftScenario();
    private final JsonHttpClient httpClient = new JsonHttpClient();

    @Test
    void victoriaLogsCentralizesServiceLogsAndExposesTraceContext() {
        httpClient.get(GAME_HEALTH_URI, null).assertStatus(200);

        await().atMost(Duration.ofSeconds(30))
                .pollInterval(Duration.ofSeconds(1))
                .untilAsserted(this::assertCentralizedLogMetadata);
    }

    @Test
    void oneTraceLinksGameTimelineAndProjectionHops() {
        var host = Actor.named("Trace host");
        var second = Actor.named("Trace second");
        var third = Actor.named("Trace third");

        var flowStart = Instant.now();
        var gameId = startGameWithThreePlayers(host, second, third);
        scenario.awaitPlayerState(
                host,
                gameId,
                candidate ->
                        candidate.eraNumber() == 1 && candidate.activeEvents().size() == 3,
                "read-service projects era-one state for the trace-continuity flow");

        // Zipkin's reporter batches and flushes spans asynchronously, so the full trace may not be visible
        // immediately after read-service's projection responds.
        await().atMost(Duration.ofSeconds(30))
                .pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() -> assertOneTraceLinksAllThreeServices(flowStart));
    }

    @Test
    void deadLetterTrafficIsObservableByTheKafkaExporter() {
        var deadLetterTopic = "game.events.dlq";
        var offsetBefore = deadLetterTopicOffsetSum(deadLetterTopic);

        try (var faultInjector = new KafkaFaultInjector()) {
            faultInjector.publishToDeadLetterTopic(
                    deadLetterTopic, "synthetic-dead-letter-record".getBytes(StandardCharsets.UTF_8));
        }

        await().atMost(Duration.ofSeconds(30))
                .pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() -> assertThat(deadLetterTopicOffsetSum(deadLetterTopic))
                        .as(
                                "kafka-exporter's %s offset sum increases after a record is published to it",
                                deadLetterTopic)
                        .isGreaterThan(offsetBefore));
    }

    @Test
    void securedApiRejectsMissingBearerToken() {
        scenario.createLobbyWithoutAuthentication("Anonymous").assertStatus(401);
    }

    @Test
    void lobbyLifecycleRejectsInvalidTransitionsAndTransfersHostBeforeClosing() {
        var originalHost = Actor.named("Original host");
        var transferredHost = Actor.named("Transferred host");
        var latePlayer = Actor.named("Late player");

        var created = scenario.as(originalHost).createLobby().assertStatus(201);
        var lobbyId = UUID.fromString(created.body().path("lobbyId").asText());
        assertThat(created.body().path("hostPlayerId").asText())
                .isEqualTo(originalHost.playerId().toString());
        assertThat(created.body().path("joinCode").asText()).isNotBlank();

        var joined = scenario.as(transferredHost).joinLobby(lobbyId).assertStatus(200);
        assertThat(joined.body().path("currentPlayers").size()).isEqualTo(2);

        scenario.as(transferredHost).joinLobby(lobbyId).assertStatus(409);
        scenario.as(originalHost).startGame(lobbyId).assertStatus(422);
        scenario.as(transferredHost).startGame(lobbyId).assertStatus(403);

        scenario.as(originalHost).leaveLobby(lobbyId).assertStatus(204);
        scenario.as(transferredHost).startGame(lobbyId).assertStatus(422);
        scenario.as(transferredHost).leaveLobby(lobbyId).assertStatus(204);
        scenario.as(latePlayer).joinLobby(lobbyId).assertStatus(404);
    }

    @Test
    void gameStartAssignsPrivateEraOneStateAndHidesItFromNonParticipants() {
        var host = Actor.named("Host");
        var playerTwo = Actor.named("Player two");
        var playerThree = Actor.named("Player three");
        var outsider = Actor.named("Outsider");
        var players = List.of(host, playerTwo, playerThree);

        var gameId = startGameWithThreePlayers(host, playerTwo, playerThree);
        dealAndSelectEraOneHands(gameId, players);

        awaitEraOneStatesAndRejectOutsider(gameId, players, outsider);
    }

    @Test
    void threeRoundCardPlayLifecycleTraversesResolutionScoringAndEraProjection() {
        var host = Actor.named("Host");
        var playerTwo = Actor.named("Player two");
        var playerThree = Actor.named("Player three");
        var outsider = Actor.named("Outsider");
        var players = List.of(host, playerTwo, playerThree);

        var gameId = startGameWithThreePlayers(host, playerTwo, playerThree);
        dealAndSelectEraOneHands(gameId, players);
        var eraOneStates = awaitEraOneStatesAndRejectOutsider(gameId, players, outsider);

        var budgetedEntry = eraOneStates.entrySet().stream()
                .filter(entry ->
                        BUDGETED_SPECIAL_BY_FACTION.containsKey(entry.getValue().myFaction()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Expected at least one player with a budgeted-special faction"));
        var budgetedPlayer = budgetedEntry.getKey();
        var budgetedSpecial =
                BUDGETED_SPECIAL_BY_FACTION.get(budgetedEntry.getValue().myFaction());

        // Both probes now have guaranteed material every run: the E2E Config Server profile's
        // `hand-deal-forced-types` forces TRACE (round-1-ineligible, not player-targeting) and NULLIFY
        // (player-targeting, not round-restricted) into every player's seven-card deal, and
        // `chooseEraOneHand` already keeps one of each when selecting the five-card hand. Neither probe can
        // be asserted on every single call, though — TRACE is only ineligible in round 1, and a probe
        // consumes no card, so which specific call ends up exercising each one still varies by player/round.
        // Tracking across the whole scenario and asserting both fired at least once keeps the guarantee
        // real without hardcoding which call site it happens on.
        var roundIneligibilityProbed = new boolean[] {false};
        var playerTargetingProbed = new boolean[] {false};

        var roundOneEvents = playEraOneRoundOne(
                gameId,
                host,
                players,
                budgetedPlayer,
                budgetedSpecial,
                roundIneligibilityProbed,
                playerTargetingProbed);
        var roundTwoEvents = playEraOneRoundTwo(
                gameId,
                host,
                players,
                budgetedPlayer,
                budgetedSpecial,
                roundOneEvents,
                roundIneligibilityProbed,
                playerTargetingProbed);
        playEraOneRoundThree(gameId, host, players, roundTwoEvents, roundIneligibilityProbed, playerTargetingProbed);

        assertThat(roundIneligibilityProbed[0])
                .as("the round-ineligibility rejection (422-12) was exercised at least once")
                .isTrue();
        assertThat(playerTargetingProbed[0])
                .as("the player-targeting counterplay was exercised at least once")
                .isTrue();

        verifyScoresAndLaterEraProjection(gameId, host, players, eraOneStates);
        verifySpecialBudgetResetsInEraTwo(gameId, budgetedPlayer, players, budgetedSpecial);
    }

    // One game, one scenario, split into ordered steps: each step below is a distinct logical concept but
    // depends on the live state the previous one left behind, so they share a single game through PER_CLASS
    // instance state rather than each re-driving an expensive setup. The order is load-bearing -- the timing
    // notes on the individual steps are only true in this sequence.
    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @TestMethodOrder(MethodOrderer.OrderAnnotation.class)
    @ExtendWith(MultiTargetScanScenario.AbortRemainingStepsOnFailure.class)
    class MultiTargetScanScenario {

        // JUnit runs the remaining steps of an ordered class after one fails, and every step here reads state
        // an earlier one assigned -- so without this, one real failure becomes nine, eight of them unrelated
        // NPEs burying the one that matters. Static because @ExtendWith constructs the watcher itself.
        private static boolean earlierStepFailed;

        private UUID gameId;
        private Actor mainScanner;
        private Actor victim;
        private Actor nullifyingPlayer;
        private Actor bystander;
        private List<Actor> allPlayers;
        private int targetCount;
        private List<ActiveEvent> targetEvents;
        private List<UUID> targetEventIds;
        private ActiveEvent stalledEvent;
        private List<UUID> unstalledEventIds;
        private PlayerState afterRoundTwo;
        private List<UUID> eraTwoTargetEventIds;
        private KafkaEventProbe bandProbe;

        static class AbortRemainingStepsOnFailure implements TestWatcher {
            @Override
            public void testFailed(ExtensionContext context, Throwable cause) {
                earlierStepFailed = true;
            }
        }

        // Reports the steps after a failure as skipped rather than as spurious failures of their own.
        @BeforeEach
        void skipOnceAStepHasFailed() {
            assumeFalse(earlierStepFailed, "an earlier step of this scenario failed");
        }

        // Closed here rather than by try-with-resources: the probe is opened in one step and read in a later
        // one, and @AfterAll still releases the consumer if any step in between fails.
        @AfterAll
        void closeBandProbe() {
            if (bandProbe != null) {
                bandProbe.close();
            }
        }

        @Test
        @Order(1)
        void roundOneScanRevealsTheTargetedEventsToTheScannerAlone() {
            var setup = setUpScanScenarioWithQualifyingGrade();
            gameId = setup.gameId();
            mainScanner = setup.mainScanner();
            victim = setup.victim();
            nullifyingPlayer = setup.nullifyingPlayer();
            bystander = setup.bystander();
            allPlayers = List.of(mainScanner, victim, nullifyingPlayer, bystander);

            var mainScanCard = scanCard(setup.mainScannerState());
            targetCount = scanTargetCount(mainScanCard, setup.mainScannerState());
            targetEvents = setup.mainScannerState().activeEvents().stream()
                    .limit(targetCount)
                    .toList();
            targetEventIds = targetEvents.stream().map(ActiveEvent::eventId).toList();

            // Victim's Scan (nullified below) shares round 1 with the main scanner's -- SCAN is
            // round-3-ineligible, so both Scans have to land here.
            scenario.as(mainScanner)
                    .playCardTargetingEvents(gameId, 1, 1, mainScanCard, targetEventIds)
                    .assertStatus(202);

            var victimStateRoundOne = awaitPlayerAtRound(victim, gameId, 1);
            var victimScanCard = scanCard(victimStateRoundOne);
            var victimTargetEventIds = victimStateRoundOne.activeEvents().stream()
                    .limit(scanTargetCount(victimScanCard, victimStateRoundOne))
                    .map(ActiveEvent::eventId)
                    .toList();
            scenario.as(victim)
                    .playCardTargetingEvents(gameId, 1, 1, victimScanCard, victimTargetEventIds)
                    .assertStatus(202);

            var nullifierStateRoundOne = awaitPlayerAtRound(nullifyingPlayer, gameId, 1);
            var nullifyCard = nullifyCard(nullifierStateRoundOne);
            var nullifyTargets = Stream.of(victim, bystander)
                    .limit(targetCountForGrade(nullifyCard.grade()))
                    .map(Actor::playerId)
                    .toList();
            scenario.as(nullifyingPlayer)
                    .playCardTargetingPlayers(gameId, 1, 1, nullifyCard, nullifyTargets)
                    .assertStatus(202);

            awaitRoundClosed(mainScanner, gameId, 1, 1, 3);

            var afterRoundOne = scenario.awaitPlayerState(
                    mainScanner,
                    gameId,
                    candidate -> candidate.revealedIntel().size() == targetCount
                            && candidate.revealedIntel().stream().allMatch(entry -> entry.observedInRound() == 1),
                    mainScanner.name() + " receives round-1 scan intel");
            assertThat(afterRoundOne.revealedIntel().stream()
                            .map(RevealedIntel::eventId)
                            .toList())
                    .as("scanned intel covers exactly the requested events")
                    .containsExactlyInAnyOrderElementsOf(targetEventIds);
            // Read at the moment round 1's reveals are confirmed delivered, so both players are shown to have
            // received nothing from a round whose reveals demonstrably landed.
            assertNoScanIntel(victim, gameId, "the nullified scanner receives no round-1 reveal");
            assertNoScanIntel(
                    nullifyingPlayer, gameId, "a non-scanning player never sees exact values or the scanned selection");
        }

        @Test
        @Order(2)
        void replayedRevealWithADuplicateEnvelopeIdCreatesNoSecondIntelEntry() {
            stalledEvent = targetEvents.get(1);
            unstalledEventIds = targetEventIds.stream()
                    .filter(eventId -> !eventId.equals(stalledEvent.eventId()))
                    .toList();
            // Round 2's only submission, by anyone, is this Stall on one covered event -- so every other covered
            // event refreshes with no action of any kind touching it. Submitted from the first step that runs
            // inside round 2, before the slower Kafka work below, so it has the whole round's margin. STALL,
            // unlike SCAN, has no round restriction. The suppression it sets up is asserted in the round-2 step.
            var roundTwoState = awaitPlayerAtRound(mainScanner, gameId, 2);
            var stallCard = roundTwoState.hand().stream()
                    .filter(card -> "STALL".equals(card.cardType()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("Main scanner has no STALL card: " + roundTwoState));
            scenario.as(mainScanner)
                    .playCard(gameId, 1, 2, stallCard, stalledEvent.eventId(), null, targetOutcome(stalledEvent))
                    .assertStatus(202);

            // Kafka-boundary fault injection: replay one round-1 reveal with a duplicate envelope id and a
            // fabricated, distinguishable value. Must run before Round 2's timer closes -- read-service accepts
            // round >= stored, so a real round-2 refresh would otherwise supersede this marker first.
            var replayEnvelopeId = UUID.randomUUID();
            var replayTarget = targetEvents.getFirst();
            var replayOutcomes = fabricatedOutcomes(replayTarget, REPLAY_PROBABILITY_MARKER);
            try (var injector = new KafkaFaultInjector()) {
                injector.publishProbabilityStateRevealed(
                        replayEnvelopeId, gameId, 1, 1, mainScanner.playerId(), replayTarget.eventId(), replayOutcomes);
                injector.publishProbabilityStateRevealed(
                        replayEnvelopeId, gameId, 1, 1, mainScanner.playerId(), replayTarget.eventId(), replayOutcomes);
            }
            var afterReplay = scenario.awaitPlayerState(
                    mainScanner,
                    gameId,
                    candidate -> candidate
                            .probabilityIntelFor(replayTarget.eventId())
                            .map(entry -> matchesFabricatedOutcomes(entry, replayTarget, REPLAY_PROBABILITY_MARKER))
                            .orElse(false),
                    mainScanner.name() + " observes the injected replay value take effect");
            assertThat(afterReplay.revealedIntel().stream()
                            .filter(entry -> entry.eventId().equals(replayTarget.eventId()))
                            .count())
                    .as("replayed reveal delivery does not create a duplicate intel entry")
                    .isEqualTo(1);
        }

        // Every assertion about live era-1 intel belongs in this step and the three that follow it, and
        // specifically in the round-2-to-round-3 window: read-service scopes myRevealedIntel to the current,
        // unfinished era, and era 1 ends within about a second of Round 3 closing (measured in CI: round-3 close
        // to the next era's start). Anything asserted about live intel after Round 3 closes is a race that
        // cannot be won -- which is why these four steps stay ordered and share one game rather than each
        // driving their own.
        @Test
        @Order(3)
        void sameRoundNullifyKeepsTheVictimsScanFromEverRevealing() {
            // Constructed before Round 2 closes, so its consumer group already has a confirmed partition
            // assignment before the real AdjustedBandsPublished for Round 2 is produced. Read three steps
            // later; see closeBandProbe.
            bandProbe = new KafkaEventProbe();

            // Nullified in round 1 -- confirm it never produces a reveal. Samples repeatedly, since a single
            // read can't prove an absence, over a window that fits inside the round it is sampling.
            assertNeverTrue(
                    () -> !PlayerState.from(scenario.as(victim)
                                    .getPlayerState(gameId)
                                    .assertStatus(200)
                                    .body())
                            .revealedIntel()
                            .isEmpty(),
                    "a same-round Nullify on the Scan suppresses its reveal",
                    Duration.ofSeconds(3));
        }

        @Test
        @Order(4)
        void roundTwoRefreshesEveryUnstalledEventAndTheStallSuppressesOnlyItsOwn() {
            awaitRoundClosed(mainScanner, gameId, 1, 2, 1);

            afterRoundTwo = scenario.awaitPlayerState(
                    mainScanner,
                    gameId,
                    candidate -> candidate.revealedIntel().size() == targetCount
                            && unstalledEventIds.stream()
                                    .allMatch(eventId -> candidate
                                            .probabilityIntelFor(eventId)
                                            .map(entry -> entry.observedInRound() == 2)
                                            .orElse(false)),
                    mainScanner.name() + " receives round-2 refreshed scan intel for every unstalled event");
            assertThat(afterRoundTwo
                            .probabilityIntelFor(stalledEvent.eventId())
                            .orElseThrow()
                            .observedInRound())
                    .as("a same-round Stall suppresses the reveal of only the event it covered")
                    .isEqualTo(1);
            assertNoScanIntel(victim, gameId, "the nullified scanner still sees nothing after round 2 reveals");
            assertNoScanIntel(nullifyingPlayer, gameId, "a non-scanning player still sees nothing after round 2");
        }

        // Asserts only which events are present, not their round number, so it proves re-fetching mid-era
        // returns the same covered selection without leaking it to anyone else.
        @Test
        @Order(5)
        void reconnectRefetchPreservesTheCoveredSelectionWithoutLeakingIt() {
            var reconnectState = scenario.awaitPlayerState(
                    mainScanner,
                    gameId,
                    candidate -> candidate.revealedIntel().size() == targetCount,
                    mainScanner.name() + " reconnect re-fetch preserves intel");
            assertThat(reconnectState.revealedIntel().stream()
                            .map(RevealedIntel::eventId)
                            .toList())
                    .containsExactlyInAnyOrderElementsOf(targetEventIds);
            assertNoScanIntel(nullifyingPlayer, gameId, "reconnect re-fetch leaks no scan intel to another player");
        }

        // Compared only for the unstalled events, whose round-2 exact values were produced at the same round
        // close as the band publication itself. Reads the snapshot the round-2 step already captured, so it
        // stays correct however long the probe takes -- including past era 1's end.
        @Test
        @Order(6)
        void exactRevealedValuesAgreeWithThePublishedPublicBand() {
            var bandPublication = bandProbe
                    .awaitBandPublication(gameId, 1, Duration.ofSeconds(30))
                    .orElseThrow(() -> new AssertionError("AdjustedBandsPublished never observed for era 1"));
            for (var eventId : unstalledEventIds) {
                var revealed = afterRoundTwo.probabilityIntelFor(eventId).orElseThrow();
                for (var outcome : revealed.outcomes()) {
                    var realBand = KafkaEventProbe.bandFor(bandPublication, eventId, outcome.outcomeId())
                            .orElseThrow(() -> new AssertionError(
                                    "No public band for event " + eventId + " outcome " + outcome.outcomeId()));
                    assertThat(bandFor(outcome.probability()))
                            .as(
                                    "exact value for event %s outcome %s agrees with the real public band",
                                    eventId, outcome.outcomeId())
                            .isEqualTo(realBand);
                }
            }
        }

        // Round 3 is left genuinely actionless -- nobody submits -- so it closes purely on its own timer and
        // ends era 1. Deterministic era-end wait (not "era advanced or game ended"): this scenario's era 1
        // always transitions to era 2 given its card play, and asserting that specific outcome -- rather than
        // accepting either branch -- is what makes this a real proof of era-end cleanup. Direct game-end
        // cleanup is the last step's job, after era 2 is deliberately driven to completion.
        @Test
        @Order(7)
        void eraEndClearsIntelAndADelayedPriorEraRevealCannotResurrectIt() {
            var afterEra = scenario.awaitPlayerState(
                    mainScanner,
                    gameId,
                    candidate -> candidate.eraNumber() == 2
                            && candidate.pendingHand().size() == 7
                            && !candidate.activeEvents().isEmpty(),
                    mainScanner.name() + " reaches the era-2 deal");
            assertThat(afterEra.revealedIntel())
                    .as("scan intel is cleared once era 1 ends")
                    .isEmpty();

            // Kafka-boundary fault injection: a stale prior-era reveal delivered after the era boundary must
            // never resurrect intel into the now-current era's state. This runs inside the era-2 hand-selection
            // window, so it proves the absence by ordering rather than by waiting: a current-era marker for the
            // bystander follows on the same gameId-keyed partition, and once it is visible the stale reveal
            // before it has been consumed.
            var staleEvent = targetEvents.getFirst();
            var markerEvent = afterEra.activeEvents().getFirst();
            try (var injector = new KafkaFaultInjector()) {
                injector.publishProbabilityStateRevealed(
                        UUID.randomUUID(),
                        gameId,
                        1,
                        3,
                        mainScanner.playerId(),
                        staleEvent.eventId(),
                        fabricatedOutcomes(staleEvent, DEFAULT_PROBABILITY_MARKER));
                injector.publishProbabilityStateRevealed(
                        UUID.randomUUID(),
                        gameId,
                        2,
                        1,
                        bystander.playerId(),
                        markerEvent.eventId(),
                        fabricatedOutcomes(markerEvent, DEFAULT_PROBABILITY_MARKER));
            }
            scenario.awaitPlayerState(
                    bystander,
                    gameId,
                    candidate -> candidate
                            .probabilityIntelFor(markerEvent.eventId())
                            .map(entry -> matchesFabricatedOutcomes(entry, markerEvent, DEFAULT_PROBABILITY_MARKER))
                            .orElse(false),
                    bystander.name() + " observes the current-era marker published after the stale reveal");
            assertThat(PlayerState.from(scenario.as(mainScanner)
                                    .getPlayerState(gameId)
                                    .assertStatus(200)
                                    .body())
                            .probabilityIntelFor(staleEvent.eventId()))
                    .as("a delayed prior-era reveal must not resurrect intel across the era boundary")
                    .isEmpty();
        }

        // Era 2's round 2 is left genuinely actionless -- nobody submits anything, so it closes purely on its
        // own timer -- which proves an active Scan still refreshes with zero player actions in the round. Era 2
        // is where this is provable: era 1's round 3 is also actionless, but era 1 ends within about a second of
        // it closing, so its refresh is never observable.
        @Test
        @Order(8)
        void eraTwoScanRefreshesInARoundNobodyActedIn() {
            dealAndSelectHand(gameId, allPlayers, 2, TemporalRiftSystemIT::chooseScanScenarioHand);

            var eraTwoScannerState = awaitPlayerAtEraRound(mainScanner, gameId, 2, 1);
            var eraTwoScanCard = scanCard(eraTwoScannerState);
            eraTwoTargetEventIds = eraTwoScannerState.activeEvents().stream()
                    .limit(scanTargetCount(eraTwoScanCard, eraTwoScannerState))
                    .map(ActiveEvent::eventId)
                    .toList();
            scenario.as(mainScanner)
                    .playCardTargetingEvents(gameId, 2, 1, eraTwoScanCard, eraTwoTargetEventIds)
                    .assertStatus(202);
            awaitRoundClosed(mainScanner, gameId, 2, 1, 1);

            var eraTwoIntel = scenario.awaitPlayerState(
                    mainScanner,
                    gameId,
                    candidate -> candidate.eraNumber() == 2
                            && !candidate.revealedIntel().isEmpty(),
                    mainScanner.name() + " has active era-2 scan intel");
            assertThat(eraTwoIntel.revealedIntel()).isNotEmpty();

            awaitRoundClosed(mainScanner, gameId, 2, 2, 0);
            var afterActionlessRound = scenario.awaitPlayerState(
                    mainScanner,
                    gameId,
                    candidate -> candidate.eraNumber() == 2
                            && eraTwoTargetEventIds.stream()
                                    .allMatch(eventId -> candidate
                                            .probabilityIntelFor(eventId)
                                            .map(entry -> entry.observedInRound() == 2)
                                            .orElse(false)),
                    mainScanner.name() + " receives round-2 refreshed scan intel from a round nobody acted in");
            assertThat(afterActionlessRound.revealedIntel()).isNotEmpty();
        }

        // Era 2 is the E2E profile's configured max era, so driving it to completion deterministically reaches
        // GAME_ENDED (via win, collapse, or stabilization at the max-eras boundary -- the same guarantee
        // gameReachesGameEndedWithAgreeingFinalScoresAndRevealedFactions relies on) rather than opening an era 3
        // that doesn't exist. The previous step leaves the era-2 Scan's intel active, so the game ends with
        // current-era intel in place rather than an already-empty projection that would trivially satisfy this.
        @Test
        @Order(9)
        void gameEndingDirectlyFromEraTwoClearsActiveCurrentEraIntel() {
            var roundThreeStates = allPlayers.stream()
                    .collect(Collectors.toMap(player -> player, player -> awaitPlayerAtEraRound(player, gameId, 2, 3)));
            assertThat(roundThreeStates.get(mainScanner).hand())
                    .filteredOn(card -> "STALL".equals(card.cardType()))
                    .as("the main scanner holds STALL in the final era")
                    .isNotEmpty()
                    .allSatisfy(card -> assertThat(card.isPlayableThisRound())
                            .as("STALL is unavailable in the configured final era")
                            .isFalse());
            for (var player : allPlayers) {
                playAnyEligibleAction(player, allPlayers, gameId, 2, 3, roundThreeStates.get(player), List.of());
            }

            var afterGameEnd = scenario.awaitPlayerState(
                    mainScanner,
                    gameId,
                    candidate -> "GAME_ENDED".equals(candidate.phase()),
                    mainScanner.name() + " reaches GAME_ENDED directly from era 2");
            assertThat(afterGameEnd.revealedIntel())
                    .as("scan intel is cleared when the game ends directly, not only at an era boundary")
                    .isEmpty();
            assertThat(afterGameEnd.probabilityIntelFor(eraTwoTargetEventIds.getFirst()))
                    .isEmpty();
        }
    }

    private static final int SCAN_GRADE_SETUP_MAX_ATTEMPTS = 5;
    private static final int REPLAY_PROBABILITY_MARKER = 76;
    private static final int DEFAULT_PROBABILITY_MARKER = 70;

    // The bystander never acts; it exists so a grade II Nullify, which must name two opponents, can take it as
    // its second target instead of cancelling the main scanner's Scan.
    private record ScanScenarioSetup(
            UUID gameId,
            Actor mainScanner,
            PlayerState mainScannerState,
            Actor victim,
            Actor nullifyingPlayer,
            Actor bystander) {}

    // Forcing the SCAN *type* into every deal doesn't force its *grade* (WeightedCardDealer still rolls a
    // weighted grade per forced card), so which of the three players -- if any -- gets grade II/III is a
    // property of a given deal, not something assignable up front. The E2E Config Server profile biases the roll toward
    // II/III (~99.9% at least one qualifies per deal), but a single "fail loudly if none do" attempt still
    // leaves a real, if small, chance of a random CI failure. Retrying with an entirely fresh game on the rare
    // all-grade-I deal brings the compound failure probability to roughly 1 in 10^15 -- not a real CI risk --
    // without weakening the assertion or touching production dealing code.
    private ScanScenarioSetup setUpScanScenarioWithQualifyingGrade() {
        for (var attempt = 1; attempt <= SCAN_GRADE_SETUP_MAX_ATTEMPTS; attempt++) {
            var scanner = Actor.named("Scanner " + attempt);
            var victimScanner = Actor.named("Victim scanner " + attempt);
            var nullifier = Actor.named("Nullifier " + attempt);
            var bystander = Actor.named("Bystander " + attempt);
            var players = List.of(scanner, victimScanner, nullifier);

            var gameId = startGameWithPlayers(scanner, List.of(victimScanner, nullifier, bystander));
            dealAndSelectHand(
                    gameId,
                    List.of(scanner, victimScanner, nullifier, bystander),
                    1,
                    TemporalRiftSystemIT::chooseScanScenarioHand);

            var roundOneStates = players.stream()
                    .collect(Collectors.toMap(player -> player, player -> awaitPlayerAtRound(player, gameId, 1)));
            var qualifying = roundOneStates.entrySet().stream()
                    .filter(entry -> !"I".equals(scanCard(entry.getValue()).grade()))
                    .findFirst();
            if (qualifying.isPresent()) {
                var mainScanner = qualifying.get().getKey();
                var others = players.stream()
                        .filter(player -> !player.equals(mainScanner))
                        .toList();
                return new ScanScenarioSetup(
                        gameId, mainScanner, qualifying.get().getValue(), others.get(0), others.get(1), bystander);
            }
        }
        throw new AssertionError("No player's forced SCAN resolved at grade II or III across "
                + SCAN_GRADE_SETUP_MAX_ATTEMPTS
                + " independent games -- treat as a card-grade-weight regression, not chance.");
    }

    private static Card scanCard(PlayerState state) {
        return state.hand().stream()
                .filter(card -> "SCAN".equals(card.cardType()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Player has no SCAN card: " + state));
    }

    private static Card nullifyCard(PlayerState state) {
        return state.hand().stream()
                .filter(card -> "NULLIFY".equals(card.cardType()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Player has no NULLIFY card: " + state));
    }

    // A grade III Scan must name the era's complete event set, which holds one event per seat plus any event a
    // cascade or Stall carried forward, so its count comes from the active events rather than from the grade.
    private static int scanTargetCount(Card scan, PlayerState state) {
        return "III".equals(scan.grade()) ? state.activeEvents().size() : targetCountForGrade(scan.grade());
    }

    private static int targetCountForGrade(String grade) {
        return switch (grade) {
            case "I" -> 1;
            case "II" -> 2;
            case "III" -> 3;
            default -> throw new IllegalArgumentException("Unknown card grade: " + grade);
        };
    }

    private static String bandFor(int probability) {
        if (probability <= 30) {
            return "LOW";
        }
        if (probability <= 60) {
            return "MEDIUM";
        }
        return "HIGH";
    }

    // Fabricates a plausible outcome payload for a synthetic fault-injected reveal. `primaryProbability` is a
    // marker value the caller waits to observe as evidence the injected message was actually processed, not a
    // value ever asserted as "correct" on its own.
    private static List<Map<String, Object>> fabricatedOutcomes(ActiveEvent event, int primaryProbability) {
        return expectedFabricatedProbabilities(event, primaryProbability).entrySet().stream()
                .map(entry -> Map.<String, Object>of(
                        "outcomeId",
                        entry.getKey().toString(),
                        "probability",
                        entry.getValue(),
                        "isAnnihilated",
                        false,
                        "isSealed",
                        false))
                .toList();
    }

    private static Map<UUID, Integer> expectedFabricatedProbabilities(ActiveEvent event, int primaryProbability) {
        var outcomeIds = event.outcomeIds();
        var secondary = (100 - primaryProbability) / (outcomeIds.size() - 1);
        var expected = new LinkedHashMap<UUID, Integer>();
        for (var index = 0; index < outcomeIds.size(); index++) {
            expected.put(outcomeIds.get(index), index == 0 ? primaryProbability : secondary);
        }
        return expected;
    }

    // A single matching probability isn't enough evidence a real reveal couldn't produce it by chance --
    // this requires every outcome to match the complete fabricated distribution exactly.
    private static boolean matchesFabricatedOutcomes(RevealedIntel entry, ActiveEvent event, int primaryProbability) {
        var expected = expectedFabricatedProbabilities(event, primaryProbability);
        return entry.outcomes().size() == expected.size()
                && entry.outcomes().stream()
                        .allMatch(outcome ->
                                Integer.valueOf(outcome.probability()).equals(expected.get(outcome.outcomeId())));
    }

    // A point-in-time read, deliberately unlike assertNeverTrue: call it at a moment another player's reveal
    // for the same round is already confirmed delivered, so an empty result is evidence this player was
    // excluded from a delivery that demonstrably happened, not just an early read.
    private void assertNoScanIntel(Actor player, UUID gameId, String description) {
        var state = PlayerState.from(
                scenario.as(player).getPlayerState(gameId).assertStatus(200).body());
        assertThat(state.revealedIntel()).as(description).isEmpty();
    }

    // Samples `conditionAppeared` repeatedly across `window`, via Awaitility's own polling rather than a raw
    // Thread.sleep loop, and fails on the first sample where it holds true. `during(window)` is what makes this
    // prove a negative -- the assertion must keep passing for the *entire* window, not just once -- while
    // `atMost` only bounds the operation itself and is never expected to be the reason this returns.
    private static void assertNeverTrue(BooleanSupplier conditionAppeared, String description, Duration window) {
        await().atMost(window.plusSeconds(5))
                .during(window)
                .untilAsserted(() -> assertThat(conditionAppeared.getAsBoolean())
                        .as(description)
                        .isFalse());
    }

    // Every deal includes the three cards needed for the Scan, Stall, and Nullify interactions.
    private static List<UUID> chooseScanScenarioHand(List<Card> offer) {
        var kept = new ArrayList<Card>();
        for (var type : List.of("SCAN", "STALL", "NULLIFY")) {
            offer.stream()
                    .filter(card -> type.equals(card.cardType()))
                    .filter(card -> !kept.contains(card))
                    .findFirst()
                    .ifPresent(kept::add);
        }
        offer.stream()
                .filter(card -> !kept.contains(card))
                .limit(5 - kept.size())
                .forEach(kept::add);
        return kept.stream().map(Card::cardInstanceId).toList();
    }

    @Test
    void gameReachesGameEndedWithAgreeingFinalScoresAndRevealedFactions() {
        var host = Actor.named("Host");
        var playerTwo = Actor.named("Player two");
        var playerThree = Actor.named("Player three");
        var players = List.of(host, playerTwo, playerThree);

        var gameId = startGameWithThreePlayers(host, playerTwo, playerThree);
        dealAndSelectHand(gameId, players, 1, TemporalRiftSystemIT::chooseAlwaysPlayableHand);

        playUntilGameEnded(gameId, players);
        var finalStates = players.stream()
                .collect(Collectors.toMap(
                        player -> player,
                        player -> scenario.awaitPlayerState(
                                player,
                                gameId,
                                candidate -> "GAME_ENDED".equals(candidate.phase())
                                        && candidate.players().size() == players.size()
                                        && candidate.players().stream()
                                                .allMatch(view -> view.faction() != null
                                                        && !view.faction().isBlank()),
                                player.name() + " receives the final faction reveal")));

        for (var player : players) {
            assertThat(finalStates.get(player).players())
                    .as("%s sees every player's revealed faction", player.name())
                    .allSatisfy(view -> assertThat(view.faction()).isNotBlank());
        }

        verifyFinalScoresAgreeAcrossServices(gameId, host, players, finalStates);

        var finalEraNumber = finalStates.get(host).eraNumber();
        var history = scenario.awaitGameHistory(
                host,
                gameId,
                candidate -> candidate.era(finalEraNumber).isPresent(),
                "game history is durable through the final era");
        for (var eraNumber = 1; eraNumber <= finalEraNumber; eraNumber++) {
            var finalEraNumberCopy = eraNumber;
            var era = history.era(eraNumber)
                    .orElseThrow(() -> new AssertionError("Missing history entry for era " + finalEraNumberCopy));
            assertThat(era.outcomes().size() + era.cascadedEvents().size())
                    .as("era %d history reflects resolved or cascaded outcomes", eraNumber)
                    .isGreaterThan(0);
        }
    }

    // Five seats put every faction at the table, so the Revisionist, Eraser and Activist always play. Every action is
    // chosen by this test, so each expected score is derived from what actually happened (the real winners and
    // `consequentialErasures` timeline published) and compared with what game-service scored:
    //   - Rewrite: the era's winner decides a hit (+4) or a miss (-1), through the served SECRET_OUTCOME_MISSED.
    //   - Expose: +2 only when the exposed Round-1 signature is on the event the Activist declared that era. Era one
    //     exposes a signature on the declared event, era two one on another event, so both branches are certain.
    //   - Annihilate: a credit is only legal for an erasure timeline listed as consequential.
    // The roll decides whether a given Rewrite hits and whether a given erasure changes the winner, so one game cannot
    // force every branch of those two. The domain tests pin each branch; this test proves the services agree.
    @Test
    void contestedYieldRulesScoreTheSameWayTimelineAndGameServiceDecidedThem() {
        var players = Stream.of("Host", "Player two", "Player three", "Player four", "Player five")
                .map(Actor::named)
                .toList();
        try (var outcomeProbe = new KafkaEventProbe()) {
            var gameId = startGameWithPlayers(players.getFirst(), players.subList(1, players.size()));
            dealAndSelectHand(gameId, players, 1, TemporalRiftSystemIT::chooseHandKeepingPush);

            var contestedEras = new ArrayList<ContestedEra>();
            var previousEventIds = Set.<UUID>of();
            for (var eraNumber = 1; eraNumber <= E2E_MAX_ERAS; eraNumber++) {
                var era = playContestedEra(gameId, players, eraNumber, previousEventIds);
                contestedEras.add(era);
                previousEventIds = era.eventIds();

                var currentEra = eraNumber;
                var afterEra = players.stream()
                        .collect(Collectors.toMap(
                                player -> player, player -> awaitEraAdvancedOrGameEnded(player, gameId, currentEra)));
                if ("GAME_ENDED".equals(afterEra.get(players.getFirst()).phase())) {
                    break;
                }
                for (var player : players) {
                    scenario.as(player)
                            .selectHand(
                                    gameId,
                                    currentEra + 1,
                                    chooseHandKeepingPush(afterEra.get(player).pendingHand()))
                            .assertStatus(202);
                }
            }
            for (var player : players) {
                scenario.awaitPlayerState(
                        player,
                        gameId,
                        candidate -> "GAME_ENDED".equals(candidate.phase()),
                        player.name() + " reaches GAME_ENDED");
            }

            var outcomesApplied =
                    outcomeProbe.drainOutcomesApplied(gameId, Duration.ofSeconds(5), Duration.ofMinutes(2));
            for (var era : contestedEras) {
                verifyContestedEraScores(gameId, era, outcomesApplied);
            }
        }
    }

    // One era's script: who plays what, and on which event, so the expectations can be derived afterwards.
    private record ContestedEra(
            int eraNumber,
            Actor revisionist,
            Actor eraser,
            Actor activist,
            UUID declaredEventId,
            UUID rewriteEventId,
            UUID rewriteOutcomeId,
            UUID annihilatedEventId,
            UUID annihilatedOutcomeId,
            UUID exposedEventId,
            Set<UUID> eventIds) {}

    private ContestedEra playContestedEra(UUID gameId, List<Actor> players, int eraNumber, Set<UUID> previousEventIds) {
        var states = new LinkedHashMap<Actor, PlayerState>();
        for (var player : players) {
            states.put(
                    player,
                    scenario.awaitPlayerState(
                            player,
                            gameId,
                            candidate -> candidate.eraNumber() == eraNumber
                                    && candidate.myFaction() != null
                                    // Five seats draw five events per era (events-per-era by player count).
                                    && candidate.activeEvents().size() >= 3
                                    && candidate.activeEvents().stream()
                                            .noneMatch(event -> previousEventIds.contains(event.eventId())),
                            player.name() + " sees era " + eraNumber + "'s events and own faction"));
        }
        var byFaction = states.entrySet().stream()
                .collect(Collectors.toMap(entry -> entry.getValue().myFaction(), Map.Entry::getKey));
        assertThat(byFaction.keySet())
                .as("five seats seat every faction")
                .containsExactlyInAnyOrder("ERASERS", "PROPHETS", "REVISIONISTS", "WEAVERS", "ACTIVISTS");
        var activist = byFaction.get("ACTIVISTS");
        var revisionist = byFaction.get("REVISIONISTS");
        var eraser = byFaction.get("ERASERS");
        var weaver = byFaction.get("WEAVERS");

        var events = states.get(activist).activeEvents();
        // Era one: the Weaver's Push lands on the declared event, so Expose must score. Era two: on another event,
        // so Expose must not. The Rewrite event and the erased event are kept apart from each other.
        var declaredEvent = events.get(0);
        var pushedEvent = eraNumber == 1 ? events.get(0) : events.get(1);
        var rewriteEvent = events.get(2);
        var annihilatedEvent = eraNumber == 1 ? events.get(1) : events.get(0);

        declareRallyInsideTheWindow(activist, gameId, eraNumber, declaredEvent);

        awaitEveryoneAtRound(players, gameId, eraNumber, 1);
        scenario.as(revisionist)
                .playSpecial(gameId, eraNumber, 1, "REWRITE", rewriteEvent.eventId(), targetOutcome(rewriteEvent))
                .assertStatus(202);
        var weaverRoundOne = scenario.awaitPlayerState(
                weaver,
                gameId,
                candidate -> candidate.eraNumber() == eraNumber
                        && "ACTION_ROUND_1".equals(candidate.phase())
                        && candidate.hand().stream().anyMatch(card -> "PUSH".equals(card.cardType())),
                weaver.name() + " holds a Push in era " + eraNumber);
        var push = weaverRoundOne.hand().stream()
                .filter(card -> "PUSH".equals(card.cardType()))
                .findFirst()
                .orElseThrow();
        scenario.as(weaver)
                .playCard(gameId, eraNumber, 1, push, pushedEvent.eventId(), null, targetOutcome(pushedEvent))
                .assertStatus(202);

        awaitEveryoneAtRound(players, gameId, eraNumber, 2);
        scenario.as(activist)
                .playSpecialTargetingPlayer(gameId, eraNumber, 2, "EXPOSE", weaver.playerId())
                .assertStatus(202);
        scenario.as(eraser)
                .playSpecial(
                        gameId, eraNumber, 2, "ANNIHILATE", annihilatedEvent.eventId(), targetOutcome(annihilatedEvent))
                .assertStatus(202);

        // Round 3 stays empty: its timer closes it and the era resolves.
        return new ContestedEra(
                eraNumber,
                revisionist,
                eraser,
                activist,
                declaredEvent.eventId(),
                rewriteEvent.eventId(),
                targetOutcome(rewriteEvent),
                annihilatedEvent.eventId(),
                targetOutcome(annihilatedEvent),
                pushedEvent.eventId(),
                events.stream().map(ActiveEvent::eventId).collect(Collectors.toSet()));
    }

    private void awaitEveryoneAtRound(List<Actor> players, UUID gameId, int eraNumber, int roundNumber) {
        for (var player : players) {
            awaitPlayerAtEraRound(player, gameId, eraNumber, roundNumber);
        }
    }

    // The declaration window opens after the era's events are revealed and closes when Round 1 opens, so the Activist
    // retries until the window accepts it instead of guessing when it opens.
    private void declareRallyInsideTheWindow(Actor activist, UUID gameId, int eraNumber, ActiveEvent event) {
        var deadline = Instant.now().plus(Duration.ofSeconds(60));
        JsonHttpClient.Response last;
        do {
            last = scenario.as(activist).declareRally(gameId, eraNumber, event.eventId(), targetOutcome(event));
            if (last.status() == 202) {
                return;
            }
            sleepQuietly(Duration.ofMillis(500));
        } while (Instant.now().isBefore(deadline));
        throw new AssertionError("The Activist's Rally was never accepted in era " + eraNumber + ": status "
                + last.status() + " " + last.rawBody());
    }

    private static void sleepQuietly(Duration pause) {
        try {
            Thread.sleep(pause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting", e);
        }
    }

    // Keeps the Push the Expose set-up needs, then fills with cards playable in every round.
    private static List<UUID> chooseHandKeepingPush(List<Card> offer) {
        var kept = new ArrayList<Card>();
        offer.stream()
                .filter(card -> "PUSH".equals(card.cardType()))
                .findFirst()
                .ifPresent(kept::add);
        var fillers = offer.stream()
                .filter(card -> !kept.contains(card))
                .sorted(Comparator.comparingInt(card -> isRoundRestrictedType(card.cardType()) ? 1 : 0))
                .limit(5L - kept.size())
                .toList();
        kept.addAll(fillers);
        return kept.stream().map(Card::cardInstanceId).toList();
    }

    private void verifyContestedEraScores(UUID gameId, ContestedEra era, List<JsonNode> outcomesApplied) {
        var eraOutcomes = outcomesApplied.stream()
                .filter(outcome -> outcome.path("eraNumber").asInt() == era.eraNumber())
                .collect(Collectors.toMap(
                        outcome -> UUID.fromString(outcome.path("eventId").asText()),
                        Function.identity(),
                        (a, b) -> a));
        assertThat(eraOutcomes.values())
                .as("every OutcomeApplied of era %d carries the consequence list, empty when none", era.eraNumber())
                .allSatisfy(outcome -> assertThat(
                                outcome.path("consequentialErasures").isArray())
                        .isTrue());

        // Each player reads their own history: opponents' faction-identifying reasons are hidden before the reveal.
        await().atMost(Duration.ofSeconds(60))
                .pollInterval(Duration.ofSeconds(1))
                .untilAsserted(() -> {
                    var revisionistHistory = scenario.awaitScoreHistory(
                            era.revisionist(),
                            gameId,
                            history -> history.eras().stream().anyMatch(e -> e.eraNumber() == era.eraNumber()),
                            "the Revisionist's era-" + era.eraNumber() + " score history");
                    var activistHistory = scenario.awaitScoreHistory(
                            era.activist(),
                            gameId,
                            history -> history.eras().stream().anyMatch(e -> e.eraNumber() == era.eraNumber()),
                            "the Activist's era-" + era.eraNumber() + " score history");
                    var eraserHistory = scenario.awaitScoreHistory(
                            era.eraser(),
                            gameId,
                            history -> history.eras().stream().anyMatch(e -> e.eraNumber() == era.eraNumber()),
                            "the Eraser's era-" + era.eraNumber() + " score history");

                    verifyRewriteScore(era, eraOutcomes, revisionistHistory);
                    verifyExposeScore(era, activistHistory);
                    verifyAnnihilateScore(era, eraOutcomes, eraserHistory);
                });
    }

    private static void verifyRewriteScore(
            ContestedEra era, Map<UUID, JsonNode> eraOutcomes, TemporalRiftScenario.ScoreHistory history) {
        var won = history.deltas(era.eraNumber(), era.revisionist().playerId(), "SECRET_OUTCOME_WON");
        var missed = history.deltas(era.eraNumber(), era.revisionist().playerId(), "SECRET_OUTCOME_MISSED");
        var resolved = eraOutcomes.get(era.rewriteEventId());
        if (resolved == null) {
            // Stalled or cascaded: the Rewrite is neither a win nor a miss.
            assertThat(won).as("Rewrite on an unresolved event wins nothing").isEmpty();
            assertThat(missed)
                    .as("Rewrite on an unresolved event misses nothing")
                    .isEmpty();
        } else if (era.rewriteOutcomeId()
                .toString()
                .equals(resolved.path("winningOutcomeId").asText())) {
            assertThat(won)
                    .as("a Rewrite that hit")
                    .singleElement()
                    .satisfies(delta -> assertThat(delta.pointsDelta()).isEqualTo(4));
            assertThat(missed).as("a Rewrite that hit does not also miss").isEmpty();
        } else {
            assertThat(missed)
                    .as("a Rewrite that missed carries the served SECRET_OUTCOME_MISSED penalty")
                    .singleElement()
                    .satisfies(delta -> assertThat(delta.pointsDelta()).isEqualTo(-1));
            assertThat(won).as("a Rewrite that missed does not also win").isEmpty();
        }
    }

    private static void verifyExposeScore(ContestedEra era, TemporalRiftScenario.ScoreHistory history) {
        var exposed = history.deltas(era.eraNumber(), era.activist().playerId(), "EXPOSE_SIGNATURE_REVEALED");
        if (era.exposedEventId().equals(era.declaredEventId())) {
            assertThat(exposed)
                    .as("an Expose revealing a signature on the declared event scores")
                    .singleElement()
                    .satisfies(delta -> assertThat(delta.pointsDelta()).isEqualTo(2));
        } else {
            assertThat(exposed)
                    .as("an Expose revealing a signature on another event than the declared one scores nothing")
                    .isEmpty();
        }
    }

    private static void verifyAnnihilateScore(
            ContestedEra era, Map<UUID, JsonNode> eraOutcomes, TemporalRiftScenario.ScoreHistory history) {
        var credits = history.deltas(era.eraNumber(), era.eraser().playerId(), "ANNIHILATED_OUTCOME");
        var resolved = eraOutcomes.get(era.annihilatedEventId());
        var consequential = resolved != null
                && StreamSupport.stream(resolved.path("consequentialErasures").spliterator(), false)
                        .anyMatch(id -> era.annihilatedOutcomeId().toString().equals(id.asText()));
        if (!consequential) {
            assertThat(credits)
                    .as("an erasure timeline did not list as consequential earns no Annihilate credit")
                    .isEmpty();
        } else {
            // Consequential is necessary, not sufficient: the erased outcome must also have been the leader.
            assertThat(credits).as("at most one credit for the one erasure").hasSizeLessThanOrEqualTo(1);
            credits.forEach(delta -> assertThat(delta.pointsDelta()).isEqualTo(3));
        }
    }

    // Bounded by E2E_MAX_ERAS rather than looping forever: with game.rules.max-eras set to that
    // value in the E2E Config Server profile, the game is guaranteed to reach GAME_ENDED (via win, collapse, or
    // stabilization) at or before that era's resolution, so exceeding it is a genuine defect worth failing
    // loudly on rather than silently retrying past this scenario's time budget.
    private Map<Actor, PlayerState> playUntilGameEnded(UUID gameId, List<Actor> players) {
        for (var eraNumber = 1; eraNumber <= E2E_MAX_ERAS; eraNumber++) {
            playEraToCompletion(gameId, players, eraNumber);

            var currentEra = eraNumber;
            var afterEra = players.stream()
                    .collect(Collectors.toMap(
                            player -> player, player -> awaitEraAdvancedOrGameEnded(player, gameId, currentEra)));
            if ("GAME_ENDED".equals(afterEra.get(players.getFirst()).phase())) {
                return afterEra;
            }

            for (var player : players) {
                var keptCardIds = chooseAlwaysPlayableHand(afterEra.get(player).pendingHand());
                scenario.as(player)
                        .selectHand(gameId, currentEra + 1, keptCardIds)
                        .assertStatus(202);
            }
        }
        throw new AssertionError("Game did not reach GAME_ENDED within " + E2E_MAX_ERAS + " configured eras");
    }

    // The game can end mid-era-loop (a score-threshold win or a timeline collapse) instead of only ever
    // advancing to the next era's deal (a timeline stabilization at the max-eras boundary) -- awaiting
    // either as one predicate is what makes this scenario robust to whichever terminal condition the
    // random card play actually triggers, rather than assuming era-by-era advancement is the only path.
    //
    // Unlike era one's deal (checked with hand().isEmpty() in dealAndSelectHand, since there's no prior
    // era's hand to linger), HandDealt only fills pendingHandSelection -- it never touches myHand, so a
    // later era's myHand still holds the previous era's five selected cards until this era's own
    // HandSelected resolves it. Requiring hand().isEmpty() here would wait forever for a state that never
    // occurs past era one.
    private PlayerState awaitEraAdvancedOrGameEnded(Actor player, UUID gameId, int currentEraNumber) {
        return scenario.awaitPlayerState(
                player,
                gameId,
                candidate -> "GAME_ENDED".equals(candidate.phase())
                        || (candidate.eraNumber() == currentEraNumber + 1
                                && candidate.pendingHand().size() == 7),
                player.name() + " reaches GAME_ENDED or the era-" + (currentEraNumber + 1) + " deal");
    }

    private void playEraToCompletion(UUID gameId, List<Actor> players, int eraNumber) {
        var previousRoundEvents = List.<ActiveEvent>of();
        for (var roundNumber = 1; roundNumber <= 3; roundNumber++) {
            var round = roundNumber;
            var states = players.stream()
                    .collect(Collectors.toMap(
                            player -> player, player -> awaitPlayerAtEraRound(player, gameId, eraNumber, round)));
            // Checked every round of every era, not just once at the start: a premature reveal in a later
            // era would otherwise slip past a scenario that only ever looked at era one.
            for (var state : states.values()) {
                assertThat(state.players())
                        .as("factions stay hidden before FactionRevealed (era %d round %d)", eraNumber, round)
                        .isNotEmpty()
                        .allSatisfy(view -> assertThat(view.faction()).isNull());
            }
            for (var player : players) {
                playAnyEligibleAction(
                        player, players, gameId, eraNumber, round, states.get(player), previousRoundEvents);
            }
            previousRoundEvents = states.get(players.getFirst()).activeEvents();
        }
    }

    // A lightweight, always-non-probing submission: issue #7's scenario already proves duplicate/forged/
    // round-ineligible rejection and the once-per-era special budget, so this only needs to advance every
    // round with a valid action wherever one is available -- a player with nothing eligible is simply
    // skipped, letting the round's own timer close it, exactly as production allows.
    private void playAnyEligibleAction(
            Actor player,
            List<Actor> allPlayers,
            UUID gameId,
            int eraNumber,
            int roundNumber,
            PlayerState state,
            List<ActiveEvent> previousRoundEvents) {
        // An early Stall locks this target for later rounds; the dedicated Scan scenario covers that interaction.
        var eligible = state.hand().stream()
                .filter(Card::isPlayableThisRound)
                .filter(card -> !"STALL".equals(card.cardType()) || roundNumber == 3)
                .toList();
        if (eligible.isEmpty()) {
            return;
        }

        var card = eligible.stream()
                .filter(candidate -> !"TRACE".equals(candidate.cardType()) || !previousRoundEvents.isEmpty())
                .findFirst()
                .orElse(null);
        if (card == null) {
            return;
        }
        if (PLAYER_TARGETING_CARD_TYPES.contains(card.cardType())) {
            playAgainstPlayers(player, gameId, eraNumber, roundNumber, card, opponentTargets(card, player, allPlayers))
                    .assertStatus(202);
            return;
        }

        if (DECOY.equals(card.cardType())) {
            scenario.as(player)
                    .playDecoy(gameId, eraNumber, roundNumber, card, DECOY_DISGUISE)
                    .assertStatus(202);
            return;
        }

        if (MULTI_TARGET_CARD_TYPES.contains(card.cardType())) {
            var targetEventIds = state.activeEvents().stream()
                    .limit(scanTargetCount(card, state))
                    .map(ActiveEvent::eventId)
                    .toList();
            scenario.as(player)
                    .playCardTargetingEvents(gameId, eraNumber, roundNumber, card, targetEventIds)
                    .assertStatus(202);
            return;
        }

        var event = targetEventFor(card, state.activeEvents(), previousRoundEvents);
        var sourceOutcomeId = TWO_OUTCOME_CARD_TYPES.contains(card.cardType()) ? sourceOutcome(event) : null;
        scenario.as(player)
                .playCard(gameId, eraNumber, roundNumber, card, event.eventId(), sourceOutcomeId, targetOutcome(event))
                .assertStatus(202);
    }

    private void verifyFinalScoresAgreeAcrossServices(
            UUID gameId, Actor host, List<Actor> players, Map<Actor, PlayerState> finalStates) {
        // FactionRevealed's unidentified-faction bonus is awarded reactively in game-service after
        // GameEnded already published its score snapshot, so game-service's own
        // /scores can briefly lag read-service's projection. Polling for convergence rather than comparing
        // two independent one-shot reads is what makes this assertion race-free instead of flaky.
        var finalScores = scenario.awaitScores(
                host,
                gameId,
                board -> players.stream().allMatch(player -> scoresAgree(board, player, finalStates.get(player))),
                "game-service scores converge with read-service's final per-player scores and revealed factions");

        for (var player : players) {
            var expected = finalStates.get(player);
            var actual = finalScores.forPlayer(player.playerId()).orElseThrow();
            assertThat(actual.score())
                    .as("%s's final score agrees between game-service and read-service", player.name())
                    .isEqualTo(expected.myScore());
            assertThat(actual.faction())
                    .as("%s's revealed faction agrees between game-service and read-service", player.name())
                    .isEqualTo(readSideFaction(expected, player));
        }
    }

    private static boolean scoresAgree(ScoreBoard board, Actor player, PlayerState readState) {
        return board.forPlayer(player.playerId())
                .filter(entry -> entry.score() == readState.myScore())
                .filter(entry -> entry.faction() != null && entry.faction().equals(readSideFaction(readState, player)))
                .isPresent();
    }

    private static String readSideFaction(PlayerState state, Actor player) {
        return state.players().stream()
                .filter(view -> view.playerId().equals(player.playerId()))
                .findFirst()
                .map(PlayerView::faction)
                .orElseThrow();
    }

    private List<ActiveEvent> playEraOneRoundOne(
            UUID gameId,
            Actor host,
            List<Actor> players,
            Actor budgetedPlayer,
            String budgetedSpecial,
            boolean[] roundIneligibilityProbed,
            boolean[] playerTargetingProbed) {
        var states = players.stream()
                .collect(Collectors.toMap(player -> player, player -> awaitPlayerAtRound(player, gameId, 1)));
        var roundEvents = states.get(host).activeEvents();
        for (var player : players) {
            var state = states.get(player);
            if (player.equals(budgetedPlayer)) {
                playBudgetedSpecial(
                                player,
                                players,
                                gameId,
                                1,
                                1,
                                budgetedSpecial,
                                state.activeEvents().getFirst())
                        .assertStatus(202);
            } else {
                submitEligibleAction(
                        player, players, gameId, 1, state, List.of(), roundIneligibilityProbed, playerTargetingProbed);
            }
        }
        awaitRoundClosed(host, gameId, 1, 1, players.size());
        return roundEvents;
    }

    private List<ActiveEvent> playEraOneRoundTwo(
            UUID gameId,
            Actor host,
            List<Actor> players,
            Actor budgetedPlayer,
            String budgetedSpecial,
            List<ActiveEvent> previousRoundEvents,
            boolean[] roundIneligibilityProbed,
            boolean[] playerTargetingProbed) {
        var otherPlayers = players.stream()
                .filter(player -> !player.equals(budgetedPlayer))
                .toList();
        var otherStates = otherPlayers.stream()
                .collect(Collectors.toMap(player -> player, player -> awaitPlayerAtRound(player, gameId, 2)));

        // Duplicate submission: PlayCardCommandHandler looks the card up in hand before ActionRound.submit()
        // ever runs its own pendingPlayerIds check, so a genuine duplicate probe needs a second, still-held
        // card, not a resubmission of the same one (that would hit CardNotInHandException, 422-01, instead of
        // the duplicate check). Which of the two non-budgeted players still holds two such cards after round
        // 1's play is a property of the random deal, not something either specific player is guaranteed to
        // have — so the prober is picked dynamically (whoever has the most) instead of assuming it's always
        // the first one.
        var duplicateProber = otherPlayers.stream()
                .max(Comparator.comparingInt(player ->
                        eligibleEventTargetingCards(otherStates.get(player)).size()))
                .orElseThrow();
        var plainSubmitter = otherPlayers.stream()
                .filter(player -> !player.equals(duplicateProber))
                .findFirst()
                .orElseThrow();

        var proberCards = eligibleEventTargetingCards(otherStates.get(duplicateProber));
        assertThat(proberCards)
                .as("at least one non-budgeted player needs two eligible event-targeting cards to probe duplicate"
                        + " submission")
                .hasSizeGreaterThanOrEqualTo(2);
        var firstCard = proberCards.get(0);
        var secondCard = proberCards.get(1);
        var proberEvent =
                targetEventFor(firstCard, otherStates.get(duplicateProber).activeEvents(), previousRoundEvents);
        var firstSource = TWO_OUTCOME_CARD_TYPES.contains(firstCard.cardType()) ? sourceOutcome(proberEvent) : null;
        scenario.as(duplicateProber)
                .playCard(gameId, 1, 2, firstCard, proberEvent.eventId(), firstSource, targetOutcome(proberEvent))
                .assertStatus(202);

        var secondEvent =
                targetEventFor(secondCard, otherStates.get(duplicateProber).activeEvents(), previousRoundEvents);
        var secondSource = TWO_OUTCOME_CARD_TYPES.contains(secondCard.cardType()) ? sourceOutcome(secondEvent) : null;
        var duplicate = scenario.as(duplicateProber)
                .playCard(gameId, 1, 2, secondCard, secondEvent.eventId(), secondSource, targetOutcome(secondEvent));
        duplicate.assertStatus(409);
        assertThat(duplicate.body().path("code").asText()).isEqualTo("409-02");

        // Forged target: an owned card against a fabricated event/outcome id is rejected before round
        // mutation, so the submitting player can still submit normally afterward.
        var budgetedState = awaitPlayerAtRound(budgetedPlayer, gameId, 2);
        var budgetedCard = eligibleEventTargetingCard(budgetedState);
        var forged = scenario.as(budgetedPlayer)
                .playCard(gameId, 1, 2, budgetedCard, UUID.randomUUID(), null, UUID.randomUUID());
        forged.assertStatus(422);
        assertThat(forged.body().path("code").asText()).isEqualTo("422-06");

        var budgetedEvent = targetEventFor(budgetedCard, budgetedState.activeEvents(), previousRoundEvents);
        var budgetedSource =
                TWO_OUTCOME_CARD_TYPES.contains(budgetedCard.cardType()) ? sourceOutcome(budgetedEvent) : null;
        scenario.as(budgetedPlayer)
                .playCard(
                        gameId,
                        1,
                        2,
                        budgetedCard,
                        budgetedEvent.eventId(),
                        budgetedSource,
                        targetOutcome(budgetedEvent))
                .assertStatus(202);

        // Once-per-era budget: the budget check runs before ActionRound's own duplicate check, so reusing
        // the special after already submitting a card this round still fails with the budget's own code.
        var reuse = playBudgetedSpecial(budgetedPlayer, players, gameId, 1, 2, budgetedSpecial, budgetedEvent);
        reuse.assertStatus(409);
        assertThat(reuse.body().path("code").asText()).isEqualTo("409-10");

        submitEligibleAction(
                plainSubmitter,
                players,
                gameId,
                2,
                otherStates.get(plainSubmitter),
                previousRoundEvents,
                roundIneligibilityProbed,
                playerTargetingProbed);

        awaitRoundClosed(host, gameId, 1, 2, players.size());
        return budgetedState.activeEvents();
    }

    private void playEraOneRoundThree(
            UUID gameId,
            Actor host,
            List<Actor> players,
            List<ActiveEvent> previousRoundEvents,
            boolean[] roundIneligibilityProbed,
            boolean[] playerTargetingProbed) {
        var states = players.stream()
                .collect(Collectors.toMap(player -> player, player -> awaitPlayerAtRound(player, gameId, 3)));
        var submitters = players.stream()
                .filter(player -> hasEligibleCard(states.get(player)))
                .limit(2)
                .toList();
        assertThat(submitters)
                .as("two players need a Round 3-eligible card for the timer-close path")
                .hasSize(2);
        for (var player : submitters) {
            submitEligibleAction(
                    player,
                    players,
                    gameId,
                    3,
                    states.get(player),
                    previousRoundEvents,
                    roundIneligibilityProbed,
                    playerTargetingProbed);
        }
        awaitRoundClosed(host, gameId, 1, 3, submitters.size());
    }

    /**
     * Fills a player's round action. Covers two rules with guaranteed material this scenario forces into
     * every deal (see {@code hand-deal-forced-types} in the E2E Config Server profile): a round-ineligible card, probed
     * and confirmed non-consuming before the real submission, and a player-targeting card, submitted against
     * a forged then a real opponent. Which specific call ends up exercising each one still depends on
     * per-round eligibility and turn order, so both are opportunistic per call — the caller tracks whether
     * each fires at least once across the whole scenario.
     */
    private void submitEligibleAction(
            Actor player,
            List<Actor> allPlayers,
            UUID gameId,
            int roundNumber,
            PlayerState state,
            List<ActiveEvent> previousRoundEvents,
            boolean[] roundIneligibilityProbed,
            boolean[] playerTargetingProbed) {
        if (probeRoundIneligibilityIfAvailable(player, gameId, roundNumber, state)) {
            roundIneligibilityProbed[0] = true;
        }

        var playerTargetingCard = state.hand().stream()
                .filter(Card::isPlayableThisRound)
                .filter(candidate -> PLAYER_TARGETING_CARD_TYPES.contains(candidate.cardType()))
                .findFirst();
        if (playerTargetingCard.isPresent()) {
            var card = playerTargetingCard.get();
            var targets = opponentTargets(card, player, allPlayers);
            var forgedTargets = new ArrayList<>(targets);
            forgedTargets.set(0, UUID.randomUUID());
            playAgainstPlayers(player, gameId, 1, roundNumber, card, forgedTargets)
                    .assertStatus(404);
            playAgainstPlayers(player, gameId, 1, roundNumber, card, targets).assertStatus(202);
            playerTargetingProbed[0] = true;
            return;
        }

        playEligibleCard(player, gameId, roundNumber, state, previousRoundEvents);
    }

    // NULLIFY names as many distinct opponents as its grade allows; every other player-targeting card names one.
    private static List<UUID> opponentTargets(Card card, Actor player, List<Actor> allPlayers) {
        var count = "NULLIFY".equals(card.cardType()) ? targetCountForGrade(card.grade()) : 1;
        var targets = allPlayers.stream()
                .filter(candidate -> !candidate.equals(player))
                .limit(count)
                .map(Actor::playerId)
                .toList();
        assertThat(targets)
                .as("%s at grade %s needs %d opponents", card.cardType(), card.grade(), count)
                .hasSize(count);
        return targets;
    }

    private JsonHttpClient.Response playAgainstPlayers(
            Actor player, UUID gameId, int eraNumber, int roundNumber, Card card, List<UUID> targets) {
        if ("NULLIFY".equals(card.cardType())) {
            return scenario.as(player).playCardTargetingPlayers(gameId, eraNumber, roundNumber, card, targets);
        }
        return scenario.as(player).playCardTargetingPlayer(gameId, eraNumber, roundNumber, card, targets.getFirst());
    }

    private boolean probeRoundIneligibilityIfAvailable(Actor player, UUID gameId, int roundNumber, PlayerState state) {
        // SCAN's own target-shape validation always runs before round-eligibility, so a single-target
        // probe against SCAN gets 422-03, never the 422-12 this probes for -- excluded here.
        var ineligibleCard = state.hand().stream()
                .filter(card -> !card.isPlayableThisRound())
                .filter(card -> !MULTI_TARGET_CARD_TYPES.contains(card.cardType()))
                .findFirst();
        if (ineligibleCard.isEmpty()) {
            return false;
        }

        var targetEvent = state.activeEvents().getFirst();
        var rejected = scenario.as(player)
                .playCard(
                        gameId,
                        1,
                        roundNumber,
                        ineligibleCard.get(),
                        targetEvent.eventId(),
                        null,
                        targetOutcome(targetEvent));
        rejected.assertStatus(422);
        assertThat(rejected.body().path("code").asText()).isEqualTo("422-12");

        var currentState = PlayerState.from(
                scenario.as(player).getPlayerState(gameId).assertStatus(200).body());
        assertThat(currentState.pendingPlayerIds()).contains(player.playerId());
        return true;
    }

    private void playEligibleCard(
            Actor player, UUID gameId, int roundNumber, PlayerState state, List<ActiveEvent> previousRoundEvents) {
        var decoy = state.hand().stream()
                .filter(Card::isPlayableThisRound)
                .filter(candidate -> DECOY.equals(candidate.cardType()))
                .findFirst();
        if (eligibleEventTargetingCards(state).isEmpty() && decoy.isPresent()) {
            scenario.as(player)
                    .playDecoy(gameId, 1, roundNumber, decoy.get(), DECOY_DISGUISE)
                    .assertStatus(202);
            return;
        }
        var card = eligibleEventTargetingCard(state);
        var targetEvent = targetEventFor(card, state.activeEvents(), previousRoundEvents);
        var sourceOutcomeId = TWO_OUTCOME_CARD_TYPES.contains(card.cardType()) ? sourceOutcome(targetEvent) : null;
        scenario.as(player)
                .playCard(
                        gameId,
                        1,
                        roundNumber,
                        card,
                        targetEvent.eventId(),
                        sourceOutcomeId,
                        targetOutcome(targetEvent))
                .assertStatus(202);
    }

    private static Card eligibleEventTargetingCard(PlayerState state) {
        return eligibleEventTargetingCards(state).stream()
                .findFirst()
                .orElseThrow(() -> new AssertionError("No eligible event-targeting card available in " + state.hand()));
    }

    private static List<Card> eligibleEventTargetingCards(PlayerState state) {
        // Keep generic lifecycle targets available until the final action round.
        return state.hand().stream()
                .filter(Card::isPlayableThisRound)
                .filter(candidate -> !PLAYER_TARGETING_CARD_TYPES.contains(candidate.cardType()))
                .filter(candidate -> !MULTI_TARGET_CARD_TYPES.contains(candidate.cardType()))
                .filter(candidate -> !DECOY.equals(candidate.cardType()))
                .filter(candidate -> !"STALL".equals(candidate.cardType()) || "ACTION_ROUND_3".equals(state.phase()))
                .toList();
    }

    private static ActiveEvent targetEventFor(
            Card card, List<ActiveEvent> currentRoundEvents, List<ActiveEvent> previousRoundEvents) {
        var eligibleEvents = "TRACE".equals(card.cardType()) ? previousRoundEvents : currentRoundEvents;
        return eligibleEvents.stream()
                .findFirst()
                .orElseThrow(() -> new AssertionError(card.cardType() + " has no eligible event target"));
    }

    private static boolean hasEligibleCard(PlayerState state) {
        return state.hand().stream().anyMatch(Card::isPlayableThisRound);
    }

    private static boolean isRoundRestrictedType(String cardType) {
        return ROUND_ONE_INELIGIBLE_TYPES.contains(cardType) || ROUND_THREE_INELIGIBLE_TYPES.contains(cardType);
    }

    private static UUID targetOutcome(ActiveEvent event) {
        return event.outcomeIds().getFirst();
    }

    private static UUID sourceOutcome(ActiveEvent event) {
        return event.outcomeIds().get(1);
    }

    private PlayerState awaitPlayerAtRound(Actor player, UUID gameId, int roundNumber) {
        return awaitPlayerAtEraRound(player, gameId, 1, roundNumber);
    }

    private PlayerState awaitPlayerAtEraRound(Actor player, UUID gameId, int eraNumber, int roundNumber) {
        return scenario.awaitPlayerState(
                player,
                gameId,
                candidate ->
                        candidate.eraNumber() == eraNumber && ("ACTION_ROUND_" + roundNumber).equals(candidate.phase()),
                player.name() + " reaches era " + eraNumber + " round " + roundNumber);
    }

    private void awaitRoundClosed(
            Actor actor, UUID gameId, int eraNumber, int roundNumber, int expectedSubmittedCount) {
        scenario.awaitPlayerState(
                actor,
                gameId,
                candidate -> candidate.eraNumber() > eraNumber
                        || (candidate.eraNumber() == eraNumber
                                && !("ACTION_ROUND_" + roundNumber).equals(candidate.phase())),
                actor.name() + " observes action round " + roundNumber + " close after " + expectedSubmittedCount
                        + " submitted actions");
    }

    private void verifyScoresAndLaterEraProjection(
            UUID gameId, Actor host, List<Actor> players, Map<Actor, PlayerState> eraOneStates) {
        var scores = scenario.awaitScores(
                host, gameId, board -> board.eraNumber() == 1 && board.scores().size() == players.size());

        for (var player : players) {
            var laterState = scenario.awaitPlayerState(
                    player,
                    gameId,
                    candidate -> candidate.eraNumber() >= 2 && candidate.hand().size() == 5,
                    player.name() + " reaches a later era with a fresh hand");
            assertThat(laterState.myScore())
                    .isEqualTo(scores.forPlayer(player.playerId()).orElseThrow().score());
            assertThat(laterState.activeEvents()).hasSize(3);

            var eraOneCardIds = eraOneStates.get(player).hand().stream()
                    .map(Card::cardInstanceId)
                    .collect(Collectors.toSet());
            var laterCardIds =
                    laterState.hand().stream().map(Card::cardInstanceId).collect(Collectors.toSet());
            assertThat(laterCardIds)
                    .as("%s's later-era hand reuses none of era one's card instances", player.name())
                    .isNotEmpty()
                    .doesNotContainAnyElementsOf(eraOneCardIds);

            var history = scenario.awaitGameHistory(
                    player,
                    gameId,
                    candidate -> candidate.era(2).isPresent(),
                    player.name() + " era-two history is durable");
            assertThat(history.era(2).orElseThrow().myHand()).hasSize(5);
        }
    }

    private void verifySpecialBudgetResetsInEraTwo(UUID gameId, Actor player, List<Actor> players, String special) {
        var state = scenario.awaitPlayerState(
                player,
                gameId,
                candidate -> candidate.eraNumber() == 2 && "ACTION_ROUND_1".equals(candidate.phase()),
                player.name() + " reaches era two round one");
        playBudgetedSpecial(
                        player,
                        players,
                        gameId,
                        2,
                        1,
                        special,
                        state.activeEvents().getFirst())
                .assertStatus(202);
    }

    // Corrupt targets an opponent; the other budgeted specials target the event's first outcome.
    private JsonHttpClient.Response playBudgetedSpecial(
            Actor player,
            List<Actor> players,
            UUID gameId,
            int eraNumber,
            int roundNumber,
            String special,
            ActiveEvent targetEvent) {
        if (CORRUPT.equals(special)) {
            var opponent = players.stream()
                    .filter(other -> !other.equals(player))
                    .findFirst()
                    .orElseThrow();
            return scenario.as(player)
                    .playSpecialTargetingPlayer(gameId, eraNumber, roundNumber, special, opponent.playerId());
        }
        return scenario.as(player)
                .playSpecial(
                        gameId, eraNumber, roundNumber, special, targetEvent.eventId(), targetOutcome(targetEvent));
    }

    private UUID startGameWithThreePlayers(Actor host, Actor playerTwo, Actor playerThree) {
        return startGameWithPlayers(host, List.of(playerTwo, playerThree));
    }

    private UUID startGameWithPlayers(Actor host, List<Actor> joiners) {
        var created = scenario.as(host).createLobby().assertStatus(201);
        var lobbyId = UUID.fromString(created.body().path("lobbyId").asText());

        for (var i = 0; i < joiners.size(); i++) {
            assertThat(scenario.as(joiners.get(i))
                            .joinLobby(lobbyId)
                            .assertStatus(200)
                            .body()
                            .path("currentPlayers")
                            .size())
                    .isEqualTo(i + 2);
        }
        scenario.as(joiners.getFirst()).startGame(lobbyId).assertStatus(403);

        var started = scenario.as(host).startGame(lobbyId).assertStatus(202);
        var gameId = UUID.fromString(started.body().path("gameId").asText());
        assertThat(gameId).isNotEqualTo(lobbyId);
        return gameId;
    }

    // `hand` is the confirmed playable hand and `pendingHand` the unresolved seven-card deal — they are
    // separate fields in the contract, not two states of one field. HandDealt fills only
    // pendingHandSelection and never touches myHand, so myHand keeps showing the previous era's five
    // selected cards (empty only for era one, which has none) until this era's own HandSelected resolves it.
    private void dealAndSelectEraOneHands(UUID gameId, List<Actor> players) {
        dealAndSelectHand(gameId, players, 1, TemporalRiftSystemIT::chooseEraOneHand);
    }

    private void dealAndSelectHand(
            UUID gameId, List<Actor> players, int eraNumber, Function<List<Card>, List<UUID>> handChooser) {
        // Round 1 cannot open until every player has selected, so all offers are awaited and selected
        // before any player's post-selection state is awaited — awaiting the post-selection state per player
        // in a single pass would deadlock the first player on a round-open signal that depends on selections
        // this loop hasn't submitted yet for the others.
        var pendingOffers = new LinkedHashMap<Actor, PlayerState>();
        for (var player : players) {
            pendingOffers.put(
                    player,
                    scenario.awaitPlayerState(
                            player,
                            gameId,
                            candidate -> candidate.eraNumber() == eraNumber
                                    && candidate.pendingHand().size() == 7,
                            player.name() + " receives the pending seven-card era-" + eraNumber + " deal"));
        }
        for (var player : players) {
            var keptCardIds = handChooser.apply(pendingOffers.get(player).pendingHand());
            scenario.as(player).selectHand(gameId, eraNumber, keptCardIds).assertStatus(202);
        }
    }

    // Unlike chooseEraOneHand (which deliberately keeps round-restricted cards to probe rejection —
    // already proven by #7's scenario), this keeps only cards playable in every round so the game-end
    // scenario's per-round submission doesn't stall on timers waiting for a player with nothing eligible.
    private static List<UUID> chooseAlwaysPlayableHand(List<Card> offer) {
        var kept = new ArrayList<Card>();
        offer.stream()
                .filter(card -> !isRoundRestrictedType(card.cardType()))
                .limit(5)
                .forEach(kept::add);
        offer.stream()
                .filter(card -> !kept.contains(card))
                .limit(5 - kept.size())
                .forEach(kept::add);
        return kept.stream().map(Card::cardInstanceId).toList();
    }

    private static List<UUID> chooseEraOneHand(List<Card> offer) {
        var kept = new ArrayList<Card>();
        offer.stream()
                .filter(card -> isRoundRestrictedType(card.cardType()))
                .findFirst()
                .ifPresent(kept::add);
        // Same bias, same reason, for the other opportunistic probe: keep a player-targeting card too if the
        // deal offers one, so the player-targeting counterplay assertion has material as often as the
        // round-ineligibility one does — not a guarantee (no deal-override hook exists to force either), but
        // both probes get the same treatment instead of only one of them being deliberately favored.
        offer.stream()
                .filter(card -> !kept.contains(card))
                .filter(card -> PLAYER_TARGETING_CARD_TYPES.contains(card.cardType()))
                .findFirst()
                .ifPresent(kept::add);
        offer.stream()
                .filter(card -> !kept.contains(card))
                .sorted(Comparator.comparingInt(card -> ROUND_THREE_INELIGIBLE_TYPES.contains(card.cardType()) ? 1 : 0))
                .limit(5 - kept.size())
                .forEach(kept::add);
        return kept.stream().map(Card::cardInstanceId).toList();
    }

    private Map<Actor, PlayerState> awaitEraOneStatesAndRejectOutsider(
            UUID gameId, List<Actor> players, Actor outsider) {
        var states = new LinkedHashMap<Actor, PlayerState>();
        for (var player : players) {
            var state = scenario.awaitPlayerState(
                    player,
                    gameId,
                    candidate -> candidate.eraNumber() == 1
                            && "ACTION_ROUND_1".equals(candidate.phase())
                            && candidate.myFaction() != null
                            && candidate.hand().size() == 5
                            && candidate.activeEvents().size() == 3
                            && candidate.players().size() == 3,
                    player.name() + " receives private era-one state");
            assertThat(state.gameId()).isEqualTo(gameId);
            assertThat(state.players())
                    .allSatisfy(view -> assertThat(view.faction()).isNull());
            states.put(player, state);
        }
        scenario.as(outsider).getPlayerState(gameId).assertStatus(404);
        return states;
    }

    private void assertCentralizedLogMetadata() {
        // Each service's presence is checked with its own app_name-filtered query, not by scanning the most-recent-N
        // window once for every service: read-service logs only warnings on anomalies (nothing on its success
        // path), so a busy run of game-service/timeline-service Kafka chatter can push its still-present events out
        // of a shared recent-N window without the pipeline itself being broken for it. `| limit 1` keeps each
        // response a single JSON object, matching JsonHttpClient's single-document body parsing — VictoriaLogs
        // returns newline-delimited JSON for multi-record results.
        for (var tag : CENTRALIZED_LOG_SERVICE_TAGS) {
            var response = httpClient.get(victoriaLogsAppNameUri(tag), null).assertStatus(200);
            assertThat(response.rawBody())
                    .as("VictoriaLogs has centralized at least one log event with app_name %s", tag)
                    .isNotBlank();
        }

        var response = httpClient.get(VICTORIALOGS_TRACE_QUERY_URI, null).assertStatus(200);
        assertThat(response.rawBody())
                .as("at least one centralized log event contains traceId (and, once unpacked, spanId alongside it)")
                .isNotBlank();
    }

    private static URI victoriaLogsAppNameUri(String appName) {
        return victoriaLogsQueryUri("app_name:=\"" + appName + "\" | limit 1");
    }

    private static URI victoriaLogsQueryUri(String logsQlQuery) {
        var query = URLEncoder.encode(logsQlQuery, StandardCharsets.UTF_8);
        return URI.create("http://localhost:15341/select/logsql/query?query=" + query);
    }

    // Proves trace continuity by asking Zipkin itself for a trace with spans from all three services, rather
    // than correlating a trace ID through service log content -- game-service and timeline-service don't
    // reliably log the game ID on this flow's happy path, and read-service logs nothing at all on its own
    // success path (see assertCentralizedLogMetadata), so no log line is a dependable source for the ID.
    private void assertOneTraceLinksAllThreeServices(Instant flowStart) {
        // No pre-flowStart padding: this flow's spans can only start at or after flowStart, and padding the
        // window earlier risks matching a different flow's trace that happened to run just before this one.
        var lookbackMillis =
                Math.max(1000, Duration.between(flowStart, Instant.now()).toMillis());
        var endTsMillis = Instant.now().toEpochMilli();
        var uri = URI.create(ZIPKIN_TRACES_BASE_URL + "?serviceName=read-service&limit=50&lookback=" + lookbackMillis
                + "&endTs=" + endTsMillis);
        var traces = httpClient.get(uri, null).assertStatus(200).body();

        var matchingTraceFound = false;
        for (var trace : traces) {
            var observedServiceNames = new HashSet<String>();
            for (var span : trace) {
                var serviceName = span.path("localEndpoint").path("serviceName").asText(null);
                if (serviceName != null) {
                    observedServiceNames.add(serviceName);
                }
            }
            if (observedServiceNames.containsAll(TRACE_CONTINUITY_SERVICE_NAMES)) {
                matchingTraceFound = true;
                break;
            }
        }
        assertThat(matchingTraceFound)
                .as(
                        "at least one trace in the last %d ms links spans from %s",
                        lookbackMillis, TRACE_CONTINUITY_SERVICE_NAMES)
                .isTrue();
    }

    private static long deadLetterTopicOffsetSum(String topic) {
        var metricsBody = fetchRawBody(KAFKA_EXPORTER_METRICS_URI);
        var offsetLinePattern = Pattern.compile("kafka_topic_partition_current_offset\\{partition=\"\\d+\",topic=\""
                + Pattern.quote(topic) + "\"} (\\d+)");
        var matcher = offsetLinePattern.matcher(metricsBody);
        var sum = 0L;
        while (matcher.find()) {
            sum += Long.parseLong(matcher.group(1));
        }
        return sum;
    }

    // kafka-exporter's /metrics endpoint returns Prometheus text exposition format, not JSON -- JsonHttpClient
    // always parses the response body as JSON, so it can't be reused for this one non-JSON endpoint.
    private static String fetchRawBody(URI uri) {
        try {
            var response = HttpClient.newHttpClient()
                    .send(
                            HttpRequest.newBuilder(uri)
                                    .timeout(Duration.ofSeconds(5))
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            return response.body();
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to fetch " + uri, exception);
        }
    }
}
