"""Trains the linear risk scorer on synthetic payments and writes its weights for Java.

Run from anywhere:  python scripts/risk/train.py

Writes:
  src/main/resources/risk/linear-1.json            weights that LinearScorer.java loads
  src/test/resources/risk/linear-1-reference.json  inputs and the scores this script gives them,
                                                   so a Java test can check Java gives the same

Plain Python with no libraries, so every line can be read and explained. The data is made up:
the point is to show a model being trained, swapped in and compared with the rules, not to
claim it catches real fraud.
"""

import json
import math
import random
from pathlib import Path

VERSION = "linear-1"
SEED = 7
DAYS = 30
TRAIN_DAYS = 20  # trained on days 0-19, evaluated on the later days 20-29
PAYMENTS_PER_DAY = 400
REVIEW_AT = 500  # same decision bands as the rules scorer
BLOCK_AT = 800

ROOT = Path(__file__).resolve().parents[2]
MODEL_FILE = ROOT / "src/main/resources/risk/linear-1.json"
REFERENCE_FILE = ROOT / "src/test/resources/risk/linear-1-reference.json"

# Names of the model's inputs, in order. Also the reasons Java reports.
NAMES = [
    "ATTEMPTS_10_MINUTES",
    "ATTEMPTS_24_HOURS",
    "NEW_RECEIVER",
    "NEW_RECEIVER_ACCOUNT",
    "NEW_PAYER_ACCOUNT",
    "SHARE_OF_BALANCE",
    "AMOUNT_VS_USUAL",
    "NO_PAYMENT_HISTORY",
]


def inputs(f):
    """Turns stored features into model inputs. LinearScorer.java must do exactly the same."""
    if f["median30d"] > 0:
        # How many times the usual payment, on a log scale and capped, so one huge value cannot dominate.
        vs_usual = max(-5.0, min(5.0, math.log(f["amount"] / f["median30d"])))
    else:
        vs_usual = 0.0
    return [
        math.log1p(f["attempts10m"]),
        math.log1p(f["attempts24h"]),
        1.0 if f["newReceiver"] else 0.0,
        1.0 if f["receiverAgeMinutes"] < 60 else 0.0,
        1.0 if f["payerAgeMinutes"] < 24 * 60 else 0.0,
        min(f["amount"] / max(f["available"], 1), 2.0),
        vs_usual,
        1.0 if f["median30d"] == 0 else 0.0,
    ]


# ---------- Synthetic payments ----------

def features(amount, available, payer_age, receiver_age, attempts10m, attempts24h, new_receiver, median):
    """One row in the same shape as RiskFeatures.java, with whole numbers like the ledger stores."""
    amount = max(1, round(amount))
    return {
        "amount": amount,
        "available": max(amount, round(available)),
        "payerAgeMinutes": payer_age,
        "receiverAgeMinutes": receiver_age,
        "attempts10m": attempts10m,
        "attemptTotal10m": attempts10m * amount,
        "attempts24h": attempts24h,
        "attemptTotal24h": attempts24h * amount,
        "newReceiver": new_receiver,
        "median30d": max(0, round(median)),
    }


def old_age(rng):
    return rng.randint(30 * 24 * 60, 900 * 24 * 60)  # 30 days to about 2.5 years, in minutes


def usual_payment(rng):
    return rng.lognormvariate(math.log(50_000), 0.8)  # around 500 rupees, in paise


def normal(rng):
    median = 0 if rng.random() < 0.10 else usual_payment(rng)
    amount = (median or usual_payment(rng)) * rng.lognormvariate(0, 0.5)
    new_receiver = rng.random() < 0.25
    receiver_age = rng.randint(1, 59) if new_receiver and rng.random() < 0.05 else old_age(rng)
    payer_age = rng.randint(1, 23 * 60) if rng.random() < 0.03 else old_age(rng)
    attempts10m = rng.choices([0, 1, 2, 3], weights=[80, 15, 4, 1])[0]
    return features(amount, amount * rng.uniform(1.5, 40), payer_age, receiver_age, attempts10m,
                    attempts10m + rng.randint(0, 6), new_receiver, median)


def card_testing(rng):
    """Many small payments in a short time, to find out which stolen card details work."""
    attempts10m = rng.randint(6, 40)
    return features(rng.randint(100, 2_000), rng.uniform(100_000, 5_000_000), old_age(rng), old_age(rng),
                    attempts10m, attempts10m + rng.randint(0, 20), rng.random() < 0.5, usual_payment(rng))


def account_takeover(rng):
    """Someone else controls the account and empties it to a receiver opened for the purpose."""
    median = usual_payment(rng)
    available = median * rng.uniform(5, 60)
    receiver_age = rng.randint(1, 59) if rng.random() < 0.7 else rng.randint(60, 7 * 24 * 60)
    attempts10m = rng.randint(0, 2)
    return features(available * rng.uniform(0.85, 1.0), available, old_age(rng), receiver_age, attempts10m,
                    attempts10m + rng.randint(0, 3), True, median)


def mule(rng):
    """A new account that receives stolen money and passes most of it on at once."""
    available = usual_payment(rng) * rng.uniform(2, 30)
    attempts10m = rng.randint(0, 3)
    median = 0 if rng.random() < 0.6 else usual_payment(rng)
    return features(available * rng.uniform(0.7, 1.0), available, rng.randint(1, 3 * 24 * 60),
                    rng.randint(1, 30 * 24 * 60), attempts10m, attempts10m + rng.randint(0, 5), True, median)


PATTERNS = [(normal, 0.97, "normal"), (card_testing, 0.01, "card testing"),
            (account_takeover, 0.01, "account takeover"), (mule, 0.01, "mule")]


def generate(rng):
    """Payments for every day, each labelled 1 for fraud and 0 for normal."""
    days = []
    for _ in range(DAYS):
        rows = []
        for _ in range(PAYMENTS_PER_DAY):
            make, _, pattern = rng.choices(PATTERNS, weights=[p[1] for p in PATTERNS])[0]
            rows.append((make(rng), 0 if pattern == "normal" else 1, pattern))
        days.append(rows)
    return days


# ---------- Logistic regression ----------

def probability(bias, weights, x):
    """Chance of fraud. Added up in this order in Java too, so both give the same number."""
    z = bias
    for w, v in zip(weights, x):
        z += w * v
    return 1.0 / (1.0 + math.exp(-z))


def score(bias, weights, f):
    return math.floor(probability(bias, weights, inputs(f)) * 1000 + 0.5)  # 0-1000, rounded half up like Java


def train(rows, epochs=400, rate=0.5, fraud_weight=10.0):
    """Gradient descent on the log loss. Fraud rows count 10 times, because they are only 3% of rows."""
    xs = [inputs(f) for f, _, _ in rows]
    ys = [y for _, y, _ in rows]
    bias, weights = 0.0, [0.0] * len(NAMES)
    total = sum(fraud_weight if y else 1.0 for y in ys)
    for _ in range(epochs):
        grad_bias, grad = 0.0, [0.0] * len(NAMES)
        for x, y in zip(xs, ys):
            # How far off the prediction is, times how much this row counts.
            error = (probability(bias, weights, x) - y) * (fraud_weight if y else 1.0)
            grad_bias += error
            for i, v in enumerate(x):
                grad[i] += error * v
        bias -= rate * grad_bias / total
        weights = [w - rate * g / total for w, g in zip(weights, grad)]
    return bias, weights


def decision(s):
    return "BLOCK" if s >= BLOCK_AT else "REVIEW" if s >= REVIEW_AT else "ALLOW"


def evaluate(bias, weights, rows):
    """On days the model never saw: of the payments stopped, how many were fraud, and how much fraud was stopped."""
    result = {}
    for name, at in (("reviewOrBlock", REVIEW_AT), ("block", BLOCK_AT)):
        stopped = [(y, p) for f, y, p in rows if score(bias, weights, f) >= at]
        fraud = sum(y for _, y, _ in rows)
        caught = sum(y for y, _ in stopped)
        result[name] = {
            "stopped": len(stopped),
            "precision": round(caught / len(stopped), 3) if stopped else None,
            "recall": round(caught / fraud, 3) if fraud else None,
        }
    for _, _, pattern in PATTERNS[1:]:
        rows_of = [f for f, _, p in rows if p == pattern]
        stopped = sum(1 for f in rows_of if score(bias, weights, f) >= REVIEW_AT)
        result["recall " + pattern] = round(stopped / len(rows_of), 3) if rows_of else None
    return result


def main():
    rng = random.Random(SEED)
    days = generate(rng)
    train_rows = [r for day in days[:TRAIN_DAYS] for r in day]
    test_rows = [r for day in days[TRAIN_DAYS:] for r in day]
    bias, weights = train(train_rows)
    evaluation = evaluate(bias, weights, test_rows)

    MODEL_FILE.parent.mkdir(parents=True, exist_ok=True)
    MODEL_FILE.write_text(json.dumps({
        "version": VERSION,
        "trainedOn": f"synthetic payments, seed {SEED}, days 0-{TRAIN_DAYS - 1}, {PAYMENTS_PER_DAY} a day",
        "names": NAMES,
        "bias": bias,
        "weights": weights,
        "evaluation": {"on": f"days {TRAIN_DAYS}-{DAYS - 1}", **evaluation},
    }, indent=2) + "\n", encoding="utf-8")

    # A spread of later payments, normal and fraud, for the Java test to score again.
    reference = [{"features": f, "score": score(bias, weights, f), "decision": decision(score(bias, weights, f))}
                 for f, _, _ in test_rows[:40] + [r for r in test_rows if r[1]][:20]]
    REFERENCE_FILE.parent.mkdir(parents=True, exist_ok=True)
    REFERENCE_FILE.write_text(json.dumps(reference, indent=2) + "\n", encoding="utf-8")

    print("weights:", {n: round(w, 3) for n, w in zip(NAMES, weights)}, "bias:", round(bias, 3))
    print("evaluation:", json.dumps(evaluation, indent=2))


if __name__ == "__main__":
    main()
