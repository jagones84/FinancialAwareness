// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 jagones84

package com.example.daysurpopt.logic

import com.example.daysurpopt.domain.FinancialInput
import com.example.daysurpopt.domain.SpecificExpense
import com.example.daysurpopt.domain.SurplusInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the 2026-12-15 Goal Solver model audit.
 *
 * Each test is red on the pre-fix engine/solver and green after the fix:
 *  1. Living expenses are spending: the utility threshold is evaluated on
 *     TOTAL spending (living costs + discretionary), and the minimum spend is
 *     not charged to capital a second time on top of them.
 *  2. The happiness threshold is a RAW (spending) utility target: age
 *     degradation affects experienced utility (the objective), but cannot make
 *     a threshold financially unreachable at any capital.
 *  3. "Stop working at X" is not "pension starts at X": bridge years have no
 *     pension income, and the TFR is pro-rated to the years actually worked.
 *  4. An inheritance dated before the current age is credited at month 0
 *     instead of silently vanishing.
 *  5. A one-off expense's utility offset does not raise the minimum spend
 *     (and therefore the capital drain) for the rest of the user's life.
 */
class GoalSolverModelFixTest {

    private fun zeroSurplus(
        workIncome: Double = 0.0,
        pensionIncome: Double = 0.0,
        pensionOutgo: Double = 0.0
    ): SurplusInput = SurplusInput(
        stipendioMensile = workIncome,
        premioRisultatoNettoAnnuale = 0.0,
        tredicesimaQuattordicesimaNetto = 0.0,
        pensioneMensileNetta = pensionIncome,
        tredicesimaQuattordicesimaNettoPensione = 0.0,
        mutuoAffitto = 0.0,
        mutuoAffittoFinoEta = 0,
        condominioLavorativa = 0.0, bolletteLavorativa = 0.0, ciboLavorativa = 0.0,
        veicoliLavorativa = 0.0, palestraLavorativa = 0.0, trasportiViaggiLavorativa = 0.0,
        saluteLavorativa = 0.0, vacanzeLavorativa = 0.0, shoppingLavorativa = 0.0, altroLavorativa = 0.0,
        condominioPensione = 0.0, bollettePensione = 0.0, ciboPensione = pensionOutgo,
        veicoliPensione = 0.0, palestraPensione = 0.0, trasportiViaggiPensione = 0.0,
        salutePensione = 0.0, vacanzePensione = 0.0, shoppingPensione = 0.0, altroPensione = 0.0
    )

    private fun base(
        etaAttuale: Int = 40,
        etaPensione: Int = 65,
        etaMorte: Int = 82,
        threshold: Double = 0.2,
        capital: Double = 0.0
    ): FinancialInput = FinancialInput(
        eredita = 0.0,
        etaRicevimentoEredita = 90,
        soldiDaConservare = 0.0,
        tfrNetto = 0.0,
        tassoGuadagnoInteresse = 0.0,
        tassoInteresseDebito = 0.0,
        sogliaMinimaFunzioneUtilita = threshold,
        capitaleIniziale = capital,
        valoreSpesaGiornalieraMaxUtilita = 82.0,
        etaAttuale = etaAttuale,
        etaPensione = etaPensione,
        etaMorte = etaMorte,
        p1SavingRatioSurplus = 0.0,
        p2EtaFineRisparmioNoCapitale = etaPensione,
        p3PercentualeCapitaleDaSpendereAnnualmente = 0.0,
        p4EtaAnticipataInizioSpesaCapitale = etaPensione,
        bonusStdWeight = 0.0
    ).withDefaultAssumptionCurves()

    // 1. Pension 1,400 with 1,490 of living costs (surplus -90/month).
    //    Monthly capital change = surplus - finalExtra, where finalExtra is
    //    the minimum EXTRA spend keeping the EXPERIENCED utility at 0.1:
    //    ~324/month at 65 rising to ~445 at 82 (degradation falls), so the
    //    total drain over 204 months is ~97k and the 100k capital just covers
    //    it. Experienced samples must clear the threshold every month: the
    //    coherence the user demanded (objective can never fall below T).
    @Test
    fun pensionDeficitAndMinimumExtra_drainExactlyByIdentity() {
        val inputs = base(etaAttuale = 65, etaPensione = 65, etaMorte = 82, threshold = 0.1, capital = 100_000.0)
        val years = calculateSimulation(
            inputs, emptyList(),
            zeroSurplus(pensionIncome = 1400.0, pensionOutgo = 1490.0)
        )
        println("DEBUG final=" + years.last().capitaleFineAnno + " minFinal=" + years.minOf { it.capitaleFineAnno } + " spend65=" + years.first().monthlySpendSamples.average() + " spend82=" + years.last().monthlySpendSamples.average() + " debtY=" + years.count { it.debtAmount > 1e-6 })
        assertTrue("plan must cover every year", years.size == 82 - 65)
        assertTrue("no debt: the drain is funded by the initial capital", years.all { it.debtAmount <= 1e-6 })
        assertTrue(
            "final capital must be the small remainder after ~97k of drain, was ${years.last().capitaleFineAnno}",
            years.last().capitaleFineAnno in 0.0..15_000.0
        )
        assertTrue(
            "EXPERIENCED utility must clear the threshold every month",
            years.all { year -> year.monthlyUtilitySamples.all { it >= 0.1 - 1e-6 } }
        )
    }

    // 2. With default curves the experienced ceiling at 82 is
    //    0.9347 x 0.312 ~ 0.29: a 0.3 EXPERIENCED threshold is unreachable at
    //    any capital and the solver must say so; 0.25 stays feasible when the
    //    income covers the (age-rising) minimum spend.
    @Test
    fun threshold03_isHonestlyInfeasibleWithDefaultCurves_and025Feasible() {
        val surplus = zeroSurplus(workIncome = 4000.0, pensionIncome = 4000.0)
        val inputs03 = base(etaAttuale = 40, etaPensione = 65, etaMorte = 82, threshold = 0.3)
        val result03 = GoalSolverLogic.solveMinimumInitialCapital(
            inputs03, emptyList(), surplus, stopWorkAge = 60, threshold = 0.3
        )
        assertTrue("0.3 experienced exceeds the default-curve ceiling ~0.29: ${result03.reason}", !result03.isFeasible)
        val inputs025 = base(etaAttuale = 40, etaPensione = 65, etaMorte = 82, threshold = 0.25)
        val result025 = GoalSolverLogic.solveMinimumInitialCapital(
            inputs025, emptyList(), surplus, stopWorkAge = 60, threshold = 0.25
        )
        assertTrue("0.25 must be feasible: ${result025.reason}", result025.isFeasible)
    }

    // 3a. Stopping at 55 with a real pension age of 67 must cost MORE than the
    //     old conflated model (pension from 55), because of the bridge years.
    @Test
    fun bridgeYears_makeEarlyStopMoreExpensiveThanPensionAtStopAge() {
        // Work income below the utility cap, so no excess accumulates while
        // working: the bridge years must be funded from initial capital.
        val surplus = zeroSurplus(workIncome = 1000.0, pensionIncome = 3000.0)
        val bridge = GoalSolverLogic.solveMinimumInitialCapital(
            base(etaAttuale = 40, etaPensione = 67, threshold = 0.2),
            emptyList(), surplus, stopWorkAge = 55, threshold = 0.2
        )
        val conflated = GoalSolverLogic.solveMinimumInitialCapital(
            base(etaAttuale = 40, etaPensione = 55, threshold = 0.2),
            emptyList(), surplus, stopWorkAge = 55, threshold = 0.2
        )
        assertTrue(bridge.isFeasible && conflated.isFeasible)
        assertTrue(
            "bridge years without pension income must require more capital " +
                "(${bridge.requiredCapital} vs ${conflated.requiredCapital})",
            bridge.requiredCapital!! > conflated.requiredCapital!! + 10_000.0
        )
    }

    // 3b. The what-if plan keeps the real pension age and pro-rates the TFR.
    @Test
    fun whatIf_keepsRealPensionAge_andProRatesTfr() {
        val base = base(etaAttuale = 40, etaPensione = 65).copy(tfrNetto = 100_000.0)
        val early = GoalSolverLogic.buildGoalWhatIfInputs(base, 0.2, 55, 0.0)
        assertEquals(65, early.etaPensione)
        assertEquals(55, early.stopWorkAge)
        assertEquals(100_000.0 * 15.0 / 25.0, early.tfrNetto, 1e-6)

        val atPension = GoalSolverLogic.buildGoalWhatIfInputs(base, 0.2, 65, 0.0)
        assertEquals(100_000.0, atPension.tfrNetto, 1e-6)
    }

    // 4. Inheritance dated before the current age: credited, not dropped.
    @Test
    fun inheritanceBeforeCurrentAge_isCredited() {
        val inputs = base(etaAttuale = 50, etaPensione = 65, etaMorte = 60, threshold = 0.0)
            .copy(eredita = 50_000.0, etaRicevimentoEredita = 45)
        val years = calculateSimulation(inputs, emptyList(), zeroSurplus())
        assertEquals(50_000.0, years.last().capitaleFineAnno, 1e-6)
    }

    // 5. A one-off expense with a negative utility offset must not change the
    //    capital trajectory: the offset scores utility, it is not a perpetual
    //    monthly charge.
    @Test
    fun oneOffExpenseOffset_doesNotChangeCapitalTrajectory() {
        val inputs = base(etaAttuale = 40, etaPensione = 65, etaMorte = 50, threshold = 0.2, capital = 100_000.0)
        val plain = calculateSimulation(inputs, emptyList(), zeroSurplus())
        val withOffset = calculateSimulation(
            inputs,
            listOf(SpecificExpense(age = 45, amount = 0.0, utilityOffset = -0.05)),
            zeroSurplus()
        )
        assertEquals(
            plain.last().capitaleFineAnno,
            withOffset.last().capitaleFineAnno,
            1e-6
        )
    }

    // 7. Sweep rows carry the lifetime objective of their goal plan, and the
    //    sweep carries the NOMINAL plan's objective (user's own plan, works to
    //    the real pension age, his actual capital) for comparison.
    @Test
    fun sweep_carriesGoalAndNominalObjectives() {
        val inputs = base(etaAttuale = 42, etaPensione = 65, etaMorte = 82, threshold = 0.22, capital = 100_000.0)
            .copy(eredita = 169_000.0, etaRicevimentoEredita = 57, tfrNetto = 100_000.0)
        val sweep = GoalSolverLogic.solveCapitalVsSavingRatio(
            inputs, emptyList(),
            zeroSurplus(workIncome = 3079.0, pensionIncome = 1400.0, pensionOutgo = 1382.0),
            stopWorkAge = 55, threshold = 0.22
        )
        val nominal = sweep.nominalObjective
        assertTrue("nominal objective must be computed", nominal != null)
        assertTrue("nominal lifetime integral must be positive", nominal!!.utilityIntegral > 0.0)
        assertEquals("nominal is evaluated at the user's actual capital", 100_000.0, sweep.currentCapital, 0.0)
        val feasible = sweep.rows.filter { it.isFeasible }
        assertTrue("at least one feasible row expected", feasible.isNotEmpty())
        assertTrue(
            "every feasible row must carry its goal plan objective",
            feasible.all { it.objective != null && it.objective!!.utilityIntegral > 0.0 && it.objective!!.fObjW.isFinite() }
        )
    }

    // 8. Equal-happiness mode: the capital that keeps the lifetime objective
    //    at least the nominal plan's must be >= the threshold-only capital
    //    (the more stringent constraint wins), and its plan's integral must
    //    actually reach the nominal integral.
    @Test
    fun equalHappiness_dominatesThresholdOnly_andReachesNominalIntegral() {
        val inputs = base(etaAttuale = 42, etaPensione = 65, etaMorte = 82, threshold = 0.22, capital = 100_000.0)
            .copy(eredita = 169_000.0, etaRicevimentoEredita = 57, tfrNetto = 100_000.0)
        val sweep = GoalSolverLogic.solveCapitalVsSavingRatio(
            inputs, emptyList(),
            zeroSurplus(workIncome = 3079.0, pensionIncome = 1400.0, pensionOutgo = 1382.0),
            stopWorkAge = 55, threshold = 0.22
        )
        val nominal = sweep.nominalObjective!!
        val row = sweep.rows.first { it.isCurrentPlan && it.isFeasible }
        assertTrue("equal-happiness capital must exist", row.equalHappinessCapital != null)
        assertTrue(
            "equal-happiness must cost at least the threshold-only capital",
            row.equalHappinessCapital!! >= row.requiredCapital!! - 1.0
        )
        val eqObj = row.equalHappinessObjective!!
        assertTrue(
            "equal plan integral ${eqObj.utilityIntegral} must reach nominal ${nominal.utilityIntegral}",
            eqObj.utilityIntegral >= nominal.utilityIntegral - 1.0
        )
        assertTrue(
            "equal plan objective ${eqObj.fObjW} must reach nominal ${nominal.fObjW}",
            eqObj.fObjW >= nominal.fObjW - 0.01
        )
    }

    // 9. Engine: a minimum-spend profile forces the monthly extra spend.
    @Test
    fun minimumSpendProfile_forcesMonthlyExtraSpend() {
        val inputs = base(etaAttuale = 40, etaPensione = 65, etaMorte = 42, threshold = 0.0, capital = 100_000.0)
            .copy(minimumExtraSpendProfile = List(24) { 500.0 })
        val years = calculateSimulation(inputs, emptyList(), zeroSurplus())
        assertTrue(years.isNotEmpty())
        assertTrue(
            "every month must spend the profile floor",
            years.all { year -> year.monthlySpendSamples.all { it >= 500.0 - 1e-6 } }
        )
    }
}
