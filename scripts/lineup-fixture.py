"""Prepare only the synthetic deal and opening. Keep normal rules and catalog identities."""
import argparse
import shutil
from pathlib import Path

import yaml


def prepare(trace, lineup):
    root = Path(__file__).resolve().parents[1]
    target = root / "target/lineups/fixture"
    target.mkdir(parents=True, exist_ok=True)
    config = root / "config-server/config-repo"
    for name in ("application", "timeline-service", "read-service"):
        shutil.copyfile(config / f"{name}.yml", target / f"{name}.yml")
    game = yaml.safe_load((config / "game-service.yml").read_text(encoding="utf-8"))
    game["game"]["rules"]["hand-deal-forced-types"] = ["PUSH", "SWING", "STALL"]
    campaign = lineup == "EWA" and trace == "independent"
    cancel = lineup == "ERWA" and trace == "contested"
    if lineup == "EPRW" or (trace == "contested" and lineup in ("ERW", "EPW")):
        game["game"]["rules"]["hand-deal-forced-types"] = ["PUSH", "SWING", "COLLIDE"]
    if cancel:
        game["game"]["rules"]["hand-deal-forced-types"] = ["PUSH", "SWING", "NULLIFY"]
    if campaign or cancel:
        game["game"]["rules"]["card-grade-weights"] = {"I": 100, "II": 0, "III": 0}
    (target / "game-service.yml").write_text(yaml.safe_dump(game), encoding="utf-8")

    source = root.parent / "game-service/src/main/resources/future-events.yml"
    catalog = yaml.safe_load(source.read_text(encoding="utf-8"))
    weights = (50, 35, 15) if trace == "independent" else (50, 30, 20)
    if campaign:
        weights = (40, 35, 25)
    for event in catalog["game"]["catalog"]["events"]:
        for outcome, weight in zip(event["outcomes"], weights, strict=True):
            outcome["probability"] = weight
    (target / "future-events.yml").write_text(yaml.safe_dump(catalog), encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("trace", choices=("independent", "contested"))
    parser.add_argument("lineup")
    args = parser.parse_args()
    prepare(args.trace, args.lineup)
