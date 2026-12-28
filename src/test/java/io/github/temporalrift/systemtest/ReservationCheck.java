package io.github.temporalrift.systemtest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

/** Reserve the tail of the preview so a single carry removes precisely the chosen draw. */
record ReservationCheck(UUID owner, String catalogId, List<String> titles, String disputedTitle, boolean displaced) {
    static boolean ready(JsonNode state, int round) {
        return switch (round) {
            case 2 -> state.hasNonNull("myForesightPreview");
            case 3 -> state.hasNonNull("myForesightReservation");
            default -> true;
        };
    }

    static ReservationCheck capture(JsonNode state, UUID owner, boolean displaced) {
        var preview = state.path("myForesightPreview");
        assertThat(preview.path("nextEraNumber").asInt()).isEqualTo(2);
        var draws = List.copyOf(preview.path("revealedEvents").values());
        assertThat(draws.size()).isEqualTo(state.path("activeEvents").size());
        var titles =
                draws.stream().map(event -> event.required("title").asText()).toList();
        return new ReservationCheck(
                owner,
                draws.getLast().required("catalogEventId").asText(),
                titles,
                state.path("activeEvents").get(0).required("title").asText(),
                displaced);
    }

    Map<String, Object> special() {
        var target = Map.of("catalogEventId", catalogId, "outcomeIndex", 0);
        return Map.of("specialAction", "FORESIGHT", "foresightMode", "RESERVE", "reservation", target);
    }

    void verifyPrivacy(Actor player, JsonNode view) {
        if (!owner.equals(player.playerId())) {
            for (var field : List.of("myForesightPreview", "myForesightReservation", "myWriting")) {
                assertThat(view.hasNonNull(field)).as("private %s", field).isFalse();
            }
            assertThat(view.toString())
                    .withFailMessage("Private reservation leaked")
                    .doesNotContain(catalogId);
        } else if ("ACTION_ROUND_3".equals(view.path("phase").asText())) {
            verifyReservation(view, "RESERVED");
        }
    }

    private JsonNode verifyReservation(JsonNode view, String status) {
        var choice = view.path("myForesightReservation");
        assertThat(choice.path("status").asText()).isEqualTo(status);
        assertThat(choice.path("playerId").asText()).isEqualTo(owner.toString());
        assertThat(choice.path("reservedEra").asInt()).isEqualTo(2);
        assertThat(choice.path("catalogEventId").asText())
                .withFailMessage("Wrong reserved draw")
                .isEqualTo(catalogId);
        assertThat(choice.path("outcomeIndex").asInt(-1)).isZero();
        assertThat(choice.hasNonNull("boundEventId")).isEqualTo(status.equals("ACTIVATED"));
        assertThat(choice.hasNonNull("boundOutcomeId")).isEqualTo(status.equals("ACTIVATED"));
        return choice;
    }

    void verifyOpening(TemporalRiftScenario scenario, Actor player, UUID gameId, StringBuilder result) {
        var status = displaced ? "EXPIRED" : "ACTIVATED";
        var view = scenario.awaitPlayerStateBody(
                player,
                gameId,
                state -> state.path("eraNumber").asInt() == 2
                        && state.path("activeEvents").size() == titles.size()
                        && status.equals(state.path("myForesightReservation")
                                .path("status")
                                .asText())
                        && (displaced || state.hasNonNull("myWriting")),
                "second era reservation " + status);
        var choice = verifyReservation(view, status);
        assertThat(view.hasNonNull("myForesightPreview")).isFalse();
        var events = view.path("activeEvents").values();
        var fresh = events.stream()
                .filter(event -> "FRESH".equals(event.path("carryOverState").asText()))
                .toList();
        assertThat(fresh.stream().map(event -> event.path("title").asText()).toList())
                .withFailMessage("Fresh draw differs from the preview")
                .isEqualTo(displaced ? titles.subList(0, titles.size() - 1) : titles);
        if (displaced) {
            assertThat(events.stream()
                            .anyMatch(event -> "STALLED"
                                            .equals(event.path("carryOverState").asText())
                                    && disputedTitle.equals(event.path("title").asText())))
                    .isTrue();
            assertThat(view.hasNonNull("myWriting")).isFalse();
        } else {
            var drawn = fresh.getLast();
            var eventId = drawn.required("eventId");
            var outcomeId = drawn.path("outcomes").get(0).required("outcomeId");
            assertThat(choice.path("boundEventId")).isEqualTo(eventId);
            assertThat(choice.path("boundOutcomeId")).isEqualTo(outcomeId);
            assertThat(view.path("myWriting").path("eventId")).isEqualTo(eventId);
            assertThat(view.path("myWriting").path("outcomeId")).isEqualTo(outcomeId);
        }
        result.append("reserve=").append(status).append(' ');
    }
}
