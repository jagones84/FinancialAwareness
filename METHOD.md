# Method

The formal model behind FinancialAwareness. Everything here is implemented in the app and
covered by tests; nothing is a simplification of the real engine.

> This document exists because a tool that touches your money must be checkable. See
> [Correctness evidence](#6-correctness-evidence) for how the numbers are verified.

---

## 1. The simulation — the only oracle

The engine is a **deterministic, monthly-step** simulation. There is no closed-form
shortcut anywhere in the app: the Goal Solver, the optimizer and the AI agent all call
this same function.

- monthly rate from the annual rate `r`: `rm = (1 + r)^(1/12) − 1`
- **reserve-first** capital rule
- explicit **debt bucket** — a shortfall is not clipped, it becomes debt
- **one-time expenses** at chosen ages, with a cumulative utility offset applying from the
  event age onward to the *experienced* utility (it never raises the spending floor)
- **forced minimum EXTRA spend**: the utility curve is calibrated on EXTRA daily
  spending (the discretionary part above living costs — the results table's
  "Extra €/d" column). The engine always spends at least the extra amount required
  to keep the raw utility of extra spending at or above the happiness threshold,
  drawing the shortfall from capital
- **three phases**: work (before the stop-work age), bridge (stop-work age → pension
  age: no work income, no pension yet, living costs continue), pension (from the real
  pension age). With no separate stop-work age the bridge is empty
- **accounting identity**: every month, `Δcapital = surplus − extraSpend` (plus interest
  and scheduled events), i.e. `income − outgo − extraSpend`. A negative surplus is a
  deficit funded by capital in full; surplus above the utility cap that is not spent
  stays in capital
- **events in the past**: an inheritance or TFR dated before the current age is credited
  at month 0 instead of silently vanishing; events at/after the death age never fire

Outputs per run: the monthly utility history `{u_m}`, the year-end debts `{d_y}`, and the
death net worth `NW`.

## 2. Utility (happiness)

Utility is an explicit, user-editable function — not a hidden heuristics:

- `u(spend)` — baseline logistic over **extra** spending (the discretionary part above
  living costs; the curve's own calibration label is "Extra daily spending")
- `fdeg(age)` — age-degradation curve (editable points)
- monthly sample: `u_m = u(spend_m) × fdeg(age_m)` — the *experienced* utility, used by
  the objective. The happiness **threshold** is a floor on that same experienced
  utility: the engine forces the extra spend whose experienced utility is ≥ T at
  every age (required raw utility = T / fdeg(age)). A feasible plan's objective can
  therefore never fall below T — the coherence the definition promises. (A brief
  2026-12-15 revision targeted the raw utility instead and could return objectives
  below the threshold; reverted the same day at the user's report. See §5 for the
  ceiling this implies.)

Both curves are editable in the app by dragging points, because the whole point is that
*your* happiness function is not my default.

## 3. The objective

```
StabilityScore = Avg / (Avg + StdDev)

fScalar = AvgUtility × ((1 − w) + w × StabilityScore)      w ∈ [0, 1]
```

`w` is a single direct weight: `w = 0` optimizes raw average happiness, `w = 1` optimizes
a plan that is happy *and* steady.

Pareto modes are **weight-free**: the knee is selected by normalized chord distance, so
the user never has to invent a `w`.

## 4. The inverse problem — Goal Solver

**Question:** *how much capital do I need TODAY to quit work at age X and never let
happiness drop below threshold T?*

**Second mode — equal happiness:** *how much capital to quit at X and keep the SAME
lifetime objective (time-averaged, stability-weighted utility) as the nominal plan?*
Mechanism: the nominal plan's monthly extra-spend profile becomes a minimum-spend
floor from the stop age on; the engine takes `max(threshold floor, profile)` each
month, so the more stringent constraint wins, and capital is bisected on the same
feasibility predicate. The locus chart plots both curves.

**User-fixed constants θ:** current age `a0`, death age `ad`, stop-work age `X`, income
streams and their end dates, scheduled expenses / inheritance / TFR schedules, interest
rates, utility and degradation curves, bequest target `L`, threshold `T`.

**Plan shape (fixed by the solver's semantics, not free):**
`stopWorkAge = P2 = P4 = X`, `P3 = 0`, the real `etaPensione` is kept — the utility
floor solves the monthly draw. The TFR is pro-rated to the years actually worked up
to `X` and paid at `X`; between `X` and the pension age the plan lives on capital
(bridge years).

**Free unknowns (2):** initial capital `C0` and saving ratio `P1`.

**Oracle:** the official simulation `S(P1, C0)` — zero simplifications.

**Feasibility:**

```
Feas(P1, C0)  ⟺  min_m u_raw,m ≥ T − 1e-6  ∧  max_y d_y ≤ 1e-6  ∧  NW ≥ L − 1
```

The utility clause is a defensive mirror: the engine floor keeps `u_raw ≥ T` at *any*
capital (the shortfall becoming debt), so the **binding** clauses are solvency and
bequest.

**Boundary, for each P1:**

```
C*(P1) = inf { C0 ≥ 0 : Feas(P1, C0) }
```

found by **bisection on the oracle**: 2 boundary checks + `ceil(log2(3e6/1000)) = 12`
steps = **14 official-simulation launches per row**, capital tolerance **1000 €**.

**Answer — the LOCUS:**

```
Λ = { (P1, C*(P1)) : P1 ∈ [0, 1] }
```

That is the boundary curve of the feasible region: for *every* saving ratio, the minimum
capital below which the plan breaks. Strictly more information than one limit pair.

### Test-proven properties

1. **Grazing** — at `(P1, C*(P1))` the history touches the threshold: `min_m u_m = T` to
   machine precision (`−5.55e-17`); below `C* − 2×tolerance` the plan is infeasible.
2. **Monotonicity** — `C*(·)` is non-increasing in `P1`: more saving needs less capital.
3. **Plateau** — where the floor binds over the whole post-stop horizon, net accumulation
   is `surplus − minSpend`, which is `P1`-independent ⇒ `C*` is flat (on real data:
   plateau from 30 %).
4. **Capital-neutrality above the boundary** — for `C0 ≥ C*(P1)` the utility history is
   **identical**; only the bequest grows.

### Worked example (real data, in-repo test)

| Stop work at | Threshold T | Minimum capital needed |
|---|---|---|
| 40 | 0.30 | ≈ 202 364 € |

Verified: `−2 000 €` ⇒ infeasible. Monotonic in `T` ✓. (This scenario uses a
floor-0.5 test degradation, so 0.30 is under its experienced ceiling ≈ 0.47.
Cross-check: the experienced floor at T = 0.30 needs ≈ 606 €/month of extra
spending at 40, rising to ≈ 1 170 €/month at 82 as degradation falls; the
present value of that rising annuity at 2 % is ≈ 202 k€. The pre-fix row read
≈ 275 391 € under the old accounting.)
present value at 2 % is ≈ 205 k€. Note: the zero-income reference scenario has no
living costs, so extra and total spending coincide there.)

## 5. Known ceiling constraint

With the **default** curves the raw utility ceiling is `≈ 0.9347` (the baseline logistic
evaluated at `BASELINE_MAX_SPESA` never reaches 1.0), and the degradation factor falls
to `≈ 0.312` at 82. The hard limit on an *experienced* threshold is therefore

```
T ≤ 0.9347 × 0.312 ≈ 0.29   (experienced ceiling at the oldest age)
```

Above it the goal is unreachable at any capital, and the solver reports exactly
that instead of returning a plan that misses the floor.

and the app validates exactly that. **History:** before 2026-12-15 the threshold was
applied to the *degraded* utility, so the effective ceiling was
`0.9347 × min(fdeg) ≈ 0.295` at death age 82 — any threshold ≳ 0.3 was declared
impossible at any capital, with a message blaming insufficient capital. That was a
modelling bug, not a property: degradation describes how much you *enjoy* spending,
not how much you must spend. The degradation curve still lowers the experienced
utility (and therefore the objective), it simply no longer gates feasibility.

## 6. Correctness evidence

- **Cross-model regression**: the engine is compared against an independent Python
  reference implementation with tolerance **1e-9** (`tools/cross_model_regression.py`).
- **GUI/agent parity**: `AgentToolParityTest` requires the agent's `RUN_SIMULATION` output
  (objective, final capital, average utility) to equal the direct engine computation,
  with and without overrides — including the happiness-threshold override.
- **Goal Solver cross-validation**: `GoalSolverCrossValidationTest` and
  `GoalSolverRandomCrossValidationTest`.
- **Engine unit tests**: `SimulationLogicTest`.

## 7. Deliberately NOT in the model

Stated plainly, so nobody assumes more than the app delivers:

- **No stochastic / Monte Carlo layer.** The engine is deterministic with explicit curves.
  "Probability of success" is a *different* question and belongs to a different tool.
- **No tax engine and no country pension rules.** You encode them as income streams.
- **Stage 2 of the inverse problem** (automatically pick the locus row maximizing `Fobj` —
  a lexicographic formulation) is **left to the user**: the locus *is* stage 1. A per-row
  `Fobj` column would automate stage 2; it is not implemented yet.
- **Android-only** at present.

## 8. Not financial advice

This is an optimization tool over a model *you* define. It does not predict markets, and
its answers are only as meaningful as your inputs and curves.
