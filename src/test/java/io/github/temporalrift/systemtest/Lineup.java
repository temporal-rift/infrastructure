package io.github.temporalrift.systemtest;

import static io.github.temporalrift.systemtest.Lineup.Faction.ACTIVISTS;
import static io.github.temporalrift.systemtest.Lineup.Faction.ERASERS;
import static io.github.temporalrift.systemtest.Lineup.Faction.PROPHETS;
import static io.github.temporalrift.systemtest.Lineup.Faction.REVISIONISTS;
import static io.github.temporalrift.systemtest.Lineup.Faction.WEAVERS;

import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

/** The ten triples, five quartets and full table. Seat order is part of each repeatable fixture. */
enum Lineup {
    EPA(ERASERS, PROPHETS, ACTIVISTS),
    ERA(ERASERS, REVISIONISTS, ACTIVISTS),
    EWA(ERASERS, WEAVERS, ACTIVISTS),
    EPR(ERASERS, PROPHETS, REVISIONISTS),
    EPW(ERASERS, PROPHETS, WEAVERS),
    ERW(ERASERS, REVISIONISTS, WEAVERS),
    PRA(PROPHETS, REVISIONISTS, ACTIVISTS),
    PWA(PROPHETS, WEAVERS, ACTIVISTS),
    RWA(REVISIONISTS, WEAVERS, ACTIVISTS),
    PRW(PROPHETS, REVISIONISTS, WEAVERS),
    EPRA(ERASERS, PROPHETS, REVISIONISTS, ACTIVISTS),
    EPWA(ERASERS, PROPHETS, WEAVERS, ACTIVISTS),
    ERWA(ERASERS, REVISIONISTS, WEAVERS, ACTIVISTS),
    EPRW(ERASERS, PROPHETS, REVISIONISTS, WEAVERS),
    PRWA(PROPHETS, REVISIONISTS, WEAVERS, ACTIVISTS),
    EPRWA(ERASERS, PROPHETS, REVISIONISTS, WEAVERS, ACTIVISTS);

    enum Faction {
        ERASERS,
        PROPHETS,
        REVISIONISTS,
        WEAVERS,
        ACTIVISTS
    }

    record Seat(int seatIndex, UUID playerId, Faction faction) {
        Actor player() {
            return new Actor(playerId, "Seat " + seatIndex, TestJwt.forPlayer(playerId));
        }
    }

    private final List<Seat> seats;

    Lineup(Faction... factions) {
        seats = IntStream.range(0, factions.length)
                .mapToObj(index -> new Seat(index, new UUID(179, index + 1L), factions[index]))
                .toList();
    }

    List<Seat> seats() {
        return seats;
    }
}
