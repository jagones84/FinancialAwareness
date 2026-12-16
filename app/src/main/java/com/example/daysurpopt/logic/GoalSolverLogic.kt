// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 jagones84

package com.example.daysurpopt.logic

import com.example.daysurpopt.domain.FinancialInput
import com.example.daysurpopt.domain.SimulationYear
import com.example.daysurpopt.domain.SpecificExpense
import com.example.daysurpopt.domain.SurplusInput
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round

/**
 * Goal Solver: answers the inverse question
 * "how much capital do I need to accumulate so that I can stop working at age X
 * while keeping my happiness (utility) at or above threshold T?".
 *
 * Semantics (2026-12-15 model fix; the previous mapping is in git history):
 *  - "Stop working at X" -> stopWorkAge = X, while etaPensione keeps the REAL
 *    pension age: between X and the pension age the plan is in bridge years
 *    (no work income, no pension yet, living costs continue). The TFR is
 *    pro-rated to the years actually worked up to X and paid at X.
 *  - "Happiness >= T" -> sogliaMinimaFunzioneUtilita = T as a floor on the
 *    EXPERIENCED utility (raw x age degradation) of EXTRA monthly spending —
 *    the same quantity the objective function averages, so a feasible plan's
 *    objective can never fall below T. The engine forces the minimum extra
 *    spend that achieves T at each age, drawing capital only for the part not
 *    already covered by income and living outgoings.
 *  - The what-if plan forces p3 = 0 (spend exactly the utility minimum, no extra
 *    percentage draw) and p2 = p4 = stopWorkAge.
 *  - "Feasible" -> no debt in any year, no legacy violation, every monthly
 *    experienced utility sample >= T.
 *
 * Feasibility is monotone in initial capital (more capital can only relax the
 * constraints under the same spending rule), so a bisection on capitaleIniziale
 * converges to the exact minimum.
 */
object GoalSolverLogic {

    const val DEFAULT_CAPITAL_TOLERANCE = 1000.0
    const val DEFAULT_CAPITAL_UPPER_BOUND = 3_000_000.0

    private const val UTILITY_EPSILON = 1e-6
    private const val DEBT_EPSILON = 1e-6

    /**
     * Builds the goal what-if inputs used by the solver: stops work at [stopWorkAge],
     * applies the happiness [threshold] and places [initialCapital] as starting capital.
     * All other assumptions (rates, curves, expenses, surplus, legacy) come from the base.
     */
    fun buildGoalWhatIfInputs(
        baseInputs: FinancialInput,
        threshold: Double,
        stopWorkAge: Int,
        initialCapital: Double,
        p1SavingRatio: Double? = null
    ): FinancialInput {
        val pensionAge = baseInputs.etaPensione
        val yearsWorked = (stopWorkAge - baseInputs.etaAttuale).coerceAtLeast(0)
        val yearsToPension = (pensionAge - baseInputs.etaAttuale).coerceAtLeast(1)
        val tfrFactor = if (stopWorkAge >= pensionAge) {
            1.0
        } else {
            (yearsWorked.toDouble() / yearsToPension.toDouble()).coerceIn(0.0, 1.0)
        }
        return baseInputs
            .withDefaultAssumptionCurves()
            .copy(
                p1SavingRatioSurplus = p1SavingRatio ?: baseInputs.p1SavingRatioSurplus,
                stopWorkAge = stopWorkAge,
                p2EtaFineRisparmioNoCapitale = stopWorkAge,
                p4EtaAnticipataInizioSpesaCapitale = stopWorkAge,
                p3PercentualeCapitaleDaSpendereAnnualmente = 0.0,
                sogliaMinimaFunzioneUtilita = threshold,
                capitaleIniziale = initialCapital,
                tfrNetto = baseInputs.tfrNetto * tfrFactor
            )
    }

    /**
     * Builds the inputs to install when the user APPLIES the solver result:
     * the full goal plan (stop work at the solved age, save until it, spend
     * exactly the utility minimum) with the required initial capital — not
     * just the capital. Applying the capital alone would run the user's own
     * plan shape and contradict the solver's promise.
     */
    fun buildGoalApplyInputs(
        baseInputs: FinancialInput,
        result: GoalSolverResult
    ): FinancialInput {
        val capital = result.requiredCapital
            ?: throw IllegalArgumentException("Cannot apply an infeasible goal result: ${result.reason}")
        return buildGoalWhatIfInputs(baseInputs, result.threshold, result.stopWorkAge, capital)
    }

    /**
     * Applies one row of the P1 sweep: installs that row's saving ratio together
     * with its required capital and the whole goal plan shape.
     */
    fun buildGoalApplyInputs(
        baseInputs: FinancialInput,
        threshold: Double,
        stopWorkAge: Int,
        row: GoalSweepRow
    ): FinancialInput {
        val capital = row.requiredCapital
            ?: throw IllegalArgumentException("Cannot apply an infeasible sweep row (P1 = ${row.p1}).")
        return buildGoalWhatIfInputs(baseInputs, threshold, stopWorkAge, capital, row.p1)
    }

    /**
     * The goal answer is a LOCUS, not a number: for every saving ratio P1 used
     * while still working there is a different minimum initial capital that lets
     * the user quit at [stopWorkAge] and never drop below [threshold] (and still
     * respect the bequest target soldiDaConservare). Higher P1 -> more saving
     * before quitting -> less capital needed today, so the locus is
     * non-increasing. The user's current P1 always gets an exact row
     * ([GoalSweepRow.isCurrentPlan]), even when it falls between grid points.
     */
    fun solveCapitalVsSavingRatio(
        baseInputs: FinancialInput,
        specificExpenses: List<SpecificExpense>,
        surplusData: SurplusInput,
        stopWorkAge: Int,
        threshold: Double,
        capitalTolerance: Double = DEFAULT_CAPITAL_TOLERANCE,
        capitalUpperBound: Double = DEFAULT_CAPITAL_UPPER_BOUND,
        p1Step: Double = 0.1
    ): GoalSweepResult {
        val validation = validateThreshold(baseInputs, threshold)
        val currentP1 = baseInputs.p1SavingRatioSurplus.coerceIn(0.0, 1.0)
        val steps = round(1.0 / p1Step).toInt().coerceIn(1, 100)
        val gridStep = 1.0 / steps
        val grid = (0..steps).map { it.toDouble() / steps }
        val nearCurrent: (Double) -> Boolean = { abs(it - currentP1) < gridStep / 4.0 }
        val p1Values = if (grid.any(nearCurrent)) grid else grid + currentP1

        // Nominal comparison baseline (user request 2026-12-15): the user's
        // OWN current plan — works until the real pension age, with his actual
        // capital and plan shape. The comparison is deliberately NOT at equal
        // conditions: each goal row is evaluated at its own required capital,
        // the nominal plan at the capital he actually has.
        val nominalYears = calculateSimulation(
            baseInputs.withDefaultAssumptionCurves(), specificExpenses, surplusData
        )
        val nominalObjective = summarizePlan(nominalYears, baseInputs)
        // The nominal plan's monthly EXTRA spend profile: the reference the
        // equal-happiness mode must never fall below after the stop age.
        val nominalSpendProfile = nominalYears.flatMap { it.monthlySpendSamples }

        val rows = p1Values.sorted().map { p1 ->
            if (!validation.isAchievable) {
                GoalSweepRow(p1, null, false, nearCurrent(p1))
            } else {
                val result = solveMinimumInitialCapital(
                    baseInputs = baseInputs.copy(p1SavingRatioSurplus = p1),
                    specificExpenses = specificExpenses,
                    surplusData = surplusData,
                    stopWorkAge = stopWorkAge,
                    threshold = threshold,
                    capitalTolerance = capitalTolerance,
                    capitalUpperBound = capitalUpperBound
                )
                val objective = if (result.isFeasible && result.requiredCapital != null) {
                    summarizePlan(
                        calculateSimulation(
                            buildGoalWhatIfInputs(
                                baseInputs.copy(p1SavingRatioSurplus = p1),
                                threshold, stopWorkAge, result.requiredCapital, p1
                            ),
                            specificExpenses,
                            surplusData
                        ),
                        baseInputs
                    )
                } else null
                val equal = if (result.isFeasible) {
                    solveCapitalForEqualHappiness(
                        baseInputs = baseInputs.copy(p1SavingRatioSurplus = p1),
                        specificExpenses = specificExpenses,
                        surplusData = surplusData,
                        stopWorkAge = stopWorkAge,
                        threshold = threshold,
                        nominalSpendProfile = nominalSpendProfile,
                        capitalTolerance = capitalTolerance,
                        capitalUpperBound = capitalUpperBound
                    )
                } else null
                val equalObjective = if (equal != null) {
                    summarizePlan(
                        calculateSimulation(
                            buildEqualHappinessWhatIfInputs(
                                baseInputs.copy(p1SavingRatioSurplus = p1),
                                threshold, stopWorkAge, equal, p1, nominalSpendProfile
                            ),
                            specificExpenses,
                            surplusData
                        ),
                        baseInputs
                    )
                } else null
                GoalSweepRow(
                    p1, result.requiredCapital, result.isFeasible, nearCurrent(p1), objective,
                    equalHappinessCapital = equal,
                    equalHappinessObjective = equalObjective
                )
            }
        }

        return GoalSweepResult(
            threshold, stopWorkAge, validation.maxAchievableUtility, rows,
            nominalObjective = nominalObjective,
            currentCapital = baseInputs.capitaleIniziale
        )
    }

    /**
     * Lifetime utility summary of one simulated plan: the INTEGRAL of the
     * experienced (age-degraded) monthly utility over the whole life, plus the
     * app's objective function at the user's current stability weight. This is
     * what lets the user judge whether retiring early is actually better than
     * the nominal keep-working plan, not just feasible.
     */
    fun summarizePlan(years: List<SimulationYear>, baseInputs: FinancialInput): PlanObjectiveSummary {
        val objectives = calculateObjectivesFromYears(years, baseInputs.bonusStdWeight, baseInputs.soldiDaConservare)
        val integral = years.sumOf { year ->
            if (year.monthlyUtilitySamples.isNotEmpty()) year.monthlyUtilitySamples.sum()
            else year.funzioneUtilita * 12.0
        }
        return PlanObjectiveSummary(
            utilityIntegral = integral,
            fObjW = objectives.fObjW,
            avgUtility = objectives.avgUtilita,
            finalCapital = objectives.finalCapital
        )
    }

    /**
     * Validates that [threshold] is achievable at all as an EXPERIENCED
     * utility floor: the maximum achievable experienced utility is the
     * utility-curve ceiling (~0.9347 with default curves) times the minimum
     * age-degradation factor over the lifespan (~0.31 at 82 with default
     * curves, so ~0.29). Above that, no amount of capital or spending can
     * keep the experienced utility at the threshold in the oldest years —
     * the solver says so instead of returning a plan whose objective falls
     * below the threshold the user set.
     */
    fun validateThreshold(baseInputs: FinancialInput, threshold: Double): GoalValidation {
        val normalized = baseInputs.withDefaultAssumptionCurves()
        val ceiling = normalized.utilityCurvePoints
            ?.filter { it.x.isFinite() && it.y.isFinite() }
            ?.maxOfOrNull { it.y }
            ?.coerceIn(0.0, 1.0)
            ?: 1.0
        val minDegradation = (normalized.etaAttuale..normalized.etaMorte)
            .minOfOrNull { funzioneDegradoPerEta(it, normalized) }
            ?.coerceIn(0.0, 1.0)
            ?: 1.0
        val maxAchievable = (ceiling * minDegradation).coerceIn(0.0, 1.0)
        return GoalValidation(
            isAchievable = threshold <= maxAchievable,
            maxAchievableUtility = maxAchievable,
            utilityCurveCeiling = ceiling,
            minDegradation = minDegradation
        )
    }

    /**
     * Bisection on the initial capital. Returns a [GoalSolverResult] whose
     * [GoalSolverResult.requiredCapital] is the minimum feasible capital (never worse
     * than [capitalTolerance] from the true minimum), or null with a human-readable
     * [GoalSolverResult.reason] when the goal cannot be reached.
     */
    fun solveMinimumInitialCapital(
        baseInputs: FinancialInput,
        specificExpenses: List<SpecificExpense>,
        surplusData: SurplusInput,
        stopWorkAge: Int,
        threshold: Double,
        capitalTolerance: Double = DEFAULT_CAPITAL_TOLERANCE,
        capitalUpperBound: Double = DEFAULT_CAPITAL_UPPER_BOUND
    ): GoalSolverResult {
        val validation = validateThreshold(baseInputs, threshold)

        fun infeasible(reason: String): GoalSolverResult =
            GoalSolverResult(
                requiredCapital = null,
                isFeasible = false,
                reason = reason,
                threshold = threshold,
                stopWorkAge = stopWorkAge,
                maxAchievableUtility = validation.maxAchievableUtility
            )

        if (stopWorkAge < baseInputs.etaAttuale || stopWorkAge >= baseInputs.etaMorte) {
            return infeasible(
                "Invalid stop-work age $stopWorkAge: it must be between the current age " +
                    "${baseInputs.etaAttuale} and the death age ${baseInputs.etaMorte}."
            )
        }

        if (threshold <= 0.0) {
            return GoalSolverResult(
                requiredCapital = 0.0,
                isFeasible = true,
                reason = null,
                threshold = threshold,
                stopWorkAge = stopWorkAge,
                maxAchievableUtility = validation.maxAchievableUtility
            )
        }

        if (!validation.isAchievable) {
            return infeasible(
                "Happiness threshold " + "%.4f".format(Locale.US, threshold) +
                    " is above the maximum achievable utility " +
                    "%.4f".format(Locale.US, validation.maxAchievableUtility) +
                    " (utility curve ceiling " + "%.4f".format(Locale.US, validation.utilityCurveCeiling) +
                    " x minimum age degradation " + "%.4f".format(Locale.US, validation.minDegradation) +
                    "). Lower the threshold or edit the curves."
            )
        }

        fun simulate(capital: Double): List<SimulationYear> =
            calculateSimulation(
                buildGoalWhatIfInputs(baseInputs, threshold, stopWorkAge, capital),
                specificExpenses,
                surplusData
            )

        fun isFeasible(years: List<SimulationYear>): Boolean {
            if (years.isEmpty()) return false
            return years.all { year ->
                year.debtAmount <= DEBT_EPSILON &&
                    !year.violazioneLascito &&
                    year.monthlyUtilitySamples.all { it >= threshold - UTILITY_EPSILON }
            }
        }

        val low = 0.0
        val high = capitalUpperBound
        if (!isFeasible(simulate(high))) {
            return infeasible(
                "Even a capital of " + "%.0f".format(Locale.US, high) +
                    " EUR cannot sustain the goal with the current plan. " +
                    "Reduce the threshold, increase income, or extend the savings phase."
            )
        }
        if (isFeasible(simulate(low))) {
            return GoalSolverResult(0.0, true, null, threshold, stopWorkAge, validation.maxAchievableUtility)
        }

        var lo = low
        var hi = high
        while (hi - lo > capitalTolerance) {
            val mid = (lo + hi) / 2.0
            if (isFeasible(simulate(mid))) hi = mid else lo = mid
        }

        return GoalSolverResult(hi, true, null, threshold, stopWorkAge, validation.maxAchievableUtility)
    }

    /**
     * What-if inputs for the equal-happiness mode: the goal plan shape plus a
     * monthly minimum-spend profile equal to the nominal plan's own spend
     * from the stop age on (before it, the profile is zero: while still
     * working the goal plan spends its surplus exactly like the nominal one
     * at the same P1). The engine takes max(threshold floor, profile) each
     * month, so the binding constraint is whichever is more stringent.
     */
    fun buildEqualHappinessWhatIfInputs(
        baseInputs: FinancialInput,
        threshold: Double,
        stopWorkAge: Int,
        initialCapital: Double,
        p1SavingRatio: Double?,
        nominalSpendProfile: List<Double>
    ): FinancialInput {
        val stopMonth = ((stopWorkAge - baseInputs.etaAttuale) * 12).coerceAtLeast(0)
        val profile = nominalSpendProfile.mapIndexed { month, spend ->
            if (month >= stopMonth) spend else 0.0
        }
        return buildGoalWhatIfInputs(baseInputs, threshold, stopWorkAge, initialCapital, p1SavingRatio)
            .copy(minimumExtraSpendProfile = profile)
    }

    /**
     * Minimum initial capital for the equal-happiness mode: quit at
     * [stopWorkAge] and, from then on, never spend less than the nominal plan
     * spends — so the lifetime utility integral/objective is at least the
     * nominal plan's, not merely above the threshold. Same feasibility
     * predicate and bisection as the threshold mode; the answer is always
     * >= the threshold-only capital (the profile floor dominates the
     * threshold floor wherever the nominal spend is higher).
     * Returns null when even [capitalUpperBound] cannot fund the profile.
     */
    fun solveCapitalForEqualHappiness(
        baseInputs: FinancialInput,
        specificExpenses: List<SpecificExpense>,
        surplusData: SurplusInput,
        stopWorkAge: Int,
        threshold: Double,
        nominalSpendProfile: List<Double>,
        capitalTolerance: Double = DEFAULT_CAPITAL_TOLERANCE,
        capitalUpperBound: Double = DEFAULT_CAPITAL_UPPER_BOUND
    ): Double? {
        fun simulate(capital: Double): List<SimulationYear> = calculateSimulation(
            buildEqualHappinessWhatIfInputs(
                baseInputs, threshold, stopWorkAge, capital,
                baseInputs.p1SavingRatioSurplus, nominalSpendProfile
            ),
            specificExpenses,
            surplusData
        )

        fun isFeasible(years: List<SimulationYear>): Boolean {
            if (years.isEmpty()) return false
            return years.all { year ->
                year.debtAmount <= DEBT_EPSILON &&
                    !year.violazioneLascito &&
                    year.monthlyUtilitySamples.all { it >= threshold - UTILITY_EPSILON }
            }
        }

        if (!isFeasible(simulate(capitalUpperBound))) return null
        if (isFeasible(simulate(0.0))) return 0.0
        var lo = 0.0
        var hi = capitalUpperBound
        while (hi - lo > capitalTolerance) {
            val mid = (lo + hi) / 2.0
            if (isFeasible(simulate(mid))) hi = mid else lo = mid
        }
        return hi
    }
}

data class GoalValidation(
    val isAchievable: Boolean,
    val maxAchievableUtility: Double,
    val utilityCurveCeiling: Double,
    val minDegradation: Double
)

data class GoalSolverResult(
    val requiredCapital: Double?,
    val isFeasible: Boolean,
    val reason: String?,
    val threshold: Double,
    val stopWorkAge: Int,
    val maxAchievableUtility: Double
)

/**
 * One point of the (P1, capital_i) locus: [requiredCapital] is the minimum
 * initial capital today that allows quitting at the stop-work age with saving
 * ratio [p1] while never dropping below the happiness threshold. Null when
 * even the upper-bound capital cannot sustain that row.
 */
data class GoalSweepRow(
    val p1: Double,
    val requiredCapital: Double?,
    val isFeasible: Boolean,
    val isCurrentPlan: Boolean,
    /** Lifetime objective of THIS row's goal plan, simulated at its required capital. */
    val objective: PlanObjectiveSummary? = null,
    /** Minimum capital for the equal-happiness mode (never spend below the nominal profile). */
    val equalHappinessCapital: Double? = null,
    /** Lifetime objective of the equal-happiness plan at its capital (>= nominal by construction). */
    val equalHappinessObjective: PlanObjectiveSummary? = null
)

data class GoalSweepResult(
    val threshold: Double,
    val stopWorkAge: Int,
    val maxAchievableUtility: Double,
    val rows: List<GoalSweepRow>,
    /** Objective of the user's nominal plan (works to pension age, actual capital). */
    val nominalObjective: PlanObjectiveSummary? = null,
    val currentCapital: Double = 0.0
)

/**
 * Lifetime utility summary of a plan: [utilityIntegral] is the sum of the
 * monthly experienced utility over the whole simulated life (utility-months),
 * [fObjW] the app's objective function at the user's stability weight.
 */
data class PlanObjectiveSummary(
    val utilityIntegral: Double,
    val fObjW: Double,
    val avgUtility: Double,
    val finalCapital: Double
)
