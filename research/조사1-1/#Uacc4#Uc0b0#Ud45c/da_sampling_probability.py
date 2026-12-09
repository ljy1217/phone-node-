#!/usr/bin/env python3
"""DAS sample detection probability; standard-library only.

Model: each requested coordinate is an independent uniform draw with
replacement, and q is the fraction of the encoded sample space withheld.
This is a simple availability model, not a complete chain-specific security proof.
"""
from math import ceil

WITHHELD_FRACTIONS = (0.10, 0.25, 0.50)
PHONE_COUNTS = (1, 2, 4, 8)
SAMPLES_PER_PHONE = 4

def detection_probability(q: float, total_samples: int) -> float:
    if not 0.0 <= q <= 1.0:
        raise ValueError("q must be in [0, 1]")
    if total_samples < 0:
        raise ValueError("sample count must be nonnegative")
    return 1.0 - (1.0 - q) ** total_samples

def samples_for_target(q: float, target: float) -> int:
    """Smallest n where 1-(1-q)^n >= target."""
    if q <= 0 or not 0 < target < 1:
        raise ValueError("need q>0 and target in (0,1)")
    n = 0
    while detection_probability(q, n) < target:
        n += 1
    return n

def without_replacement_probability(total_cells: int, withheld_cells: int, samples: int) -> float:
    """Exact probability for distinct uniformly selected coordinates."""
    if not (0 <= withheld_cells <= total_cells):
        raise ValueError("invalid withheld cell count")
    if not (0 <= samples <= total_cells):
        raise ValueError("invalid sample count")
    safe = total_cells - withheld_cells
    if samples > safe:
        return 1.0
    # Avoid huge combinations and preserve precision for small sample counts.
    miss_probability = 1.0
    for i in range(samples):
        miss_probability *= (safe - i) / (total_cells - i)
    return 1.0 - miss_probability

print("Independent uniform sampling with replacement")
print(f"samples per phone: {SAMPLES_PER_PHONE}")
print("phones,total,q=10%,q=25%,q=50%")
for phones in PHONE_COUNTS:
    n = phones * SAMPLES_PER_PHONE
    values = [100 * detection_probability(q, n) for q in WITHHELD_FRACTIONS]
    print(f"{phones},{n}," + ",".join(f"{v:.4f}%" for v in values))
print("\nSamples needed for target probability")
for q in WITHHELD_FRACTIONS:
    print(f"q={q:.0%}: 99% -> {samples_for_target(q, .99)}; 99.9% -> {samples_for_target(q, .999)}")

# Celestia 2D-RS limiting unavailable pattern, finite form from the cited DAS theorem.
# For a 2k x 2k extended square, the cited worst-case withholding count is (k+1)^2.
k = 128  # illustrative mainnet maximum extended side 2k=256; not a live block's actual size
M = (2 * k) ** 2
u = (k + 1) ** 2
print("\nCelestia-style 2D-RS finite illustration (k=128, extended square 256x256)")
print(f"space={M}, withheld={u}, withheld_fraction={u/M:.6%}")
for n in (4, 8, 16, 24, 25, 32):
    print(f"distinct samples={n}: {100*without_replacement_probability(M,u,n):.6f}%")
print("Note: theorem assumptions apply; the actual block square and network sampling/peer conditions vary.")
