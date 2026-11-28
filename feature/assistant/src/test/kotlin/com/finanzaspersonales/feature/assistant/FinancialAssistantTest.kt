package com.finanzaspersonales.feature.assistant

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.finanzaspersonales.core.common.ClosedOpenRange
import com.finanzaspersonales.core.data.AccountRepository
import com.finanzaspersonales.core.data.CategoryRepository
import com.finanzaspersonales.core.data.TransactionRepository
import com.finanzaspersonales.core.database.DefaultData
import com.finanzaspersonales.core.database.FinanzasDatabase
import com.finanzaspersonales.core.model.Money
import com.finanzaspersonales.core.model.TransactionKind
import com.finanzaspersonales.core.model.TransactionOrigin
import com.finanzaspersonales.engine.nlp.DraftKind
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
class FinancialAssistantTest {

    // 24 de noviembre de 2026, 4:00 p. m. en Colombia.
    private val now = Instant.parse("2026-11-24T21:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val all = ClosedOpenRange(Instant.EPOCH, Instant.parse("2100-01-01T00:00:00Z"))
    private lateinit var db: FinanzasDatabase
    private lateinit var accounts: AccountRepository
    private lateinit var categories: CategoryRepository
    private lateinit var transactions: TransactionRepository
    private lateinit var assistant: FinancialAssistant
    private lateinit var planning: com.finanzaspersonales.core.data.PlanningRepository

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), FinanzasDatabase::class.java)
            .allowMainThreadQueries()
            .addCallback(object : RoomDatabase.Callback() {
                override fun onCreate(db: SupportSQLiteDatabase) = DefaultData.insertInto(db, now.toEpochMilli())
            })
            .build()
        accounts = AccountRepository(db, clock)
        categories = CategoryRepository(db)
        transactions = TransactionRepository(db, clock)
        planning = com.finanzaspersonales.core.data.PlanningRepository(db, clock)
        val overview = com.finanzaspersonales.core.data.OverviewRepository(
            accounts, planning, transactions,
            com.finanzaspersonales.core.data.UserPreferences(ApplicationProvider.getApplicationContext<Context>()), clock,
        )
        assistant = FinancialAssistant(
            transactions, planning, overview,
            com.finanzaspersonales.core.data.InsightsRepository(transactions, planning, overview, clock),
            com.finanzaspersonales.core.data.StatisticsRepository(db, accounts, transactions, clock),
            clock,
        )
    }

    @After
    fun tearDown() = db.close()

    private suspend fun data(defaultName: String? = null): AssistantData {
        val list = accounts.observeAccounts().first()
        return AssistantData(list, categories.observeAll().first(), list.firstOrNull { it.name == defaultName }?.id)
    }

    private suspend fun balance(name: String) = accounts.observeAccounts().first().first { it.name == name }.balance

    @Test
    fun gastoConCuentaPredeterminadaSeGuardaDesdeElChat() = runTest {
        val d = data(defaultName = "Nequi")
        val reply = assistant.reply("Hoy gasté 15.000 en almuerzo", d)
        assertEquals(CardStatus.PENDING, reply.status)
        val card = requireNotNull(reply.card)
        assertEquals(DraftKind.EXPENSE, card.kind)
        assertEquals("Nequi", card.accountName)
        assertTrue(card.accountIsDefault)
        assertEquals("Alimentación", card.categoryName)

        assistant.save(card, d)
        assertEquals(Money.ofPesos(-15_000), balance("Nequi"))
        val saved = transactions.observe(all).first().single()
        assertEquals(TransactionOrigin.CHAT, saved.origin)
        assertEquals("Hoy has gastado \$15.000.", assistant.answer(
            com.finanzaspersonales.engine.nlp.FinanceQuery.Spent(com.finanzaspersonales.core.common.Period.DAY, null), d,
        ))
    }

    @Test
    fun laCuentaDelMensajeGanaALaPredeterminada() = runTest {
        val card = requireNotNull(assistant.reply("Pagué 20 mil de taxi con Bancolombia", data("Nequi")).card)
        assertEquals("Bancolombia", card.accountName)
        assertEquals(false, card.accountIsDefault)
    }

    @Test
    fun sinValorPreguntaCuantoFue() = runTest {
        val reply = assistant.reply("Compré un mercado", data())
        assertEquals(CardStatus.AWAITING_AMOUNT, reply.status)
        assertNull(reply.card?.amount)
        assertEquals(Money.ofPesos(85_000), assistant.amountReply("85 mil"))
    }

    @Test
    fun retiroEsTransferenciaAEfectivoYNoEsGasto() = runTest {
        val d = data("Bancolombia")
        val card = requireNotNull(assistant.reply("Retiré 200 mil del cajero", d).card)
        assertEquals(DraftKind.WITHDRAWAL, card.kind)
        assertEquals("Efectivo", card.toAccountName)
        assistant.save(card, d)
        assertEquals(Money.ofPesos(-200_000), balance("Bancolombia"))
        assertEquals(Money.ofPesos(200_000), balance("Efectivo"))
        assertTrue(transactions.totals(all).expense.isZero)
    }

    @Test
    fun prestamoMueveSaldoPeroNoEsGasto() = runTest {
        val d = data("Nequi")
        val card = requireNotNull(assistant.reply("Le presté 50 mil a mi hermano", d).card)
        assertEquals(DraftKind.LOAN_GIVEN, card.kind)
        assertEquals("Préstamos", card.categoryName)
        assistant.save(card, d)
        assertEquals(Money.ofPesos(-50_000), balance("Nequi"))
        val tx = transactions.observe(all).first().single()
        assertEquals(TransactionKind.LOAN_GIVEN, tx.kind)
        assertTrue(transactions.totals(all).expense.isZero)
    }

    @Test
    fun ingresoYConsultaDeSaldo() = runTest {
        val d = data("Bancolombia")
        assistant.save(requireNotNull(assistant.reply("Me pagaron 2.500.000 de salario", d).card), d)
        val answer = assistant.answer(com.finanzaspersonales.engine.nlp.FinanceQuery.AccountBalance("Bancolombia"), data("Bancolombia"))
        assertTrue(answer, answer.contains("\$2.500.000"))
    }

    @Test
    fun proximosPagosSinDeudasNoInventaDatos() = runTest {
        val answer = assistant.reply("¿Cuáles son mis próximos pagos?", data()).text
        assertTrue(answer, answer.contains("No tienes pagos registrados"))
    }

    @Test
    fun cuantoPuedoGastarUsaElDineroDisponible() = runTest {
        val d = data("Nequi")
        assistant.save(requireNotNull(assistant.reply("Me pagaron 400 mil", d).card), d)
        val answer = assistant.reply("¿Cuánto puedo gastar esta semana?", d).text
        assertTrue(answer, answer.contains("por semana"))
        assertTrue(answer, answer.contains("400.000"))
    }

    @Test
    fun noGuardaFechasFuturas() = runTest {
        val d = data("Nequi")
        val card = requireNotNull(assistant.reply("Gasté 10 mil en pan", d).card).copy(date = java.time.LocalDate.of(2026, 12, 1))
        val error = runCatching { assistant.save(card, d) }.exceptionOrNull()
        assertNotNull(error)
        assertTrue(transactions.observe(all).first().isEmpty())
    }

    @Test
    fun tarjetaSeGuardaYLeeEnJson() {
        val card = DraftCard(
            kind = DraftKind.EXPENSE, amount = Money(1_550_050), categoryId = 3, categoryName = "Transporte",
            description = "Taxi", date = java.time.LocalDate.of(2026, 11, 20), accountId = 2, accountName = "Nequi",
            accountIsDefault = true, counterparty = null,
        )
        assertEquals(card, DraftCard.fromJson(card.toJson()))
        assertNull(DraftCard.fromJson("{dañado"))
    }

    @Test
    fun puedoComprarUsaElDineroDisponible() = runTest {
        val d = data("Nequi")
        assistant.save(requireNotNull(assistant.reply("Me pagaron 400 mil", d).card), d)
        val yes = assistant.reply("¿Puedo comprar unos audífonos de 100.000?", d).text
        assertTrue(yes, yes.startsWith("\$100.000: Sí"))
        val no = assistant.reply("¿Puedo comprar un celular de 2 millones?", d).text
        assertTrue(no, no.contains("Mejor espera"))
    }

    @Test
    fun consejosSinDatosNoInventa() = runTest {
        val answer = assistant.reply("Dame consejos", data()).text
        assertTrue(answer, answer.contains("pocos movimientos"))
    }

    @Test
    fun patrimonioYComparacionMensual() = runTest {
        val d = data("Nequi")
        assistant.save(requireNotNull(assistant.reply("Me pagaron 400 mil", d).card), d)
        val worth = assistant.reply("¿Cuál es mi patrimonio?", d).text
        assertTrue(worth, worth.contains("\$400.000"))
        val compare = assistant.reply("¿Cómo voy comparado con el mes pasado?", d).text
        assertTrue(compare, compare.contains("No tengo movimientos del mes pasado"))
    }

    @Test
    fun aporteAlFondoDesdeElChatNoEsGasto() = runTest {
        val d = data(defaultName = "Nequi")
        val reply = assistant.reply("Aparté 350.000 para el fondo de emergencia", d)
        val card = requireNotNull(reply.card)
        assertEquals(DraftKind.SAVING, card.kind)
        assertEquals("Fondo de emergencia", card.goalName)

        assertNull(assistant.save(card, d))
        // Ninguna cuenta cambia y no se crea ningún movimiento: solo queda apartado.
        assertEquals(Money.ofPesos(0), balance("Nequi"))
        assertTrue(transactions.observe(all).first().isEmpty())
        val fund = planning.observeGoals().first().single { it.isEmergencyFund }
        assertEquals(Money.ofPesos(350_000), fund.saved)

        planning.emptyGoal(fund.id)
        assertEquals(Money.ofPesos(0), planning.observeGoals().first().single { it.isEmergencyFund }.saved)
    }

    @Test
    fun ingresoParcialSeAbonaAlIngresoFijo() = runTest {
        val d = data(defaultName = "Nequi")
        val month = java.time.YearMonth.of(2026, 11)
        planning.saveObligation(null, "Transporte primera quincena", Money.ofPesos(100_000), 15, isIncome = true, categoryId = null, accountId = null, active = true)
        val second = planning.saveObligation(null, "Transporte segunda quincena", Money.ofPesos(100_000), 30, isIncome = true, categoryId = null, accountId = null, active = true)
        val first = planning.observeObligations().first().first { it.name.startsWith("Transporte primera") }.id
        planning.markObligationPaid(first, month, accountId = null)

        val reply = assistant.reply("Me ingresaron 40 mil del transporte", d)
        val card = requireNotNull(reply.card)
        assertEquals(DraftKind.INCOME, card.kind)
        assertEquals(second, card.obligationId)

        val txId = assistant.save(card, d)
        val note = assistant.applyObligation(card, txId)
        assertTrue(note.orEmpty().contains("faltan"))
        assertEquals(Money.ofPesos(40_000), balance("Nequi"))
        assertEquals(Money.ofPesos(40_000), planning.observeObligationPartials(month).first()[second])
        assertTrue(second !in planning.observePaidObligations(month).first())

        // El resto completa el mes.
        val rest = requireNotNull(assistant.reply("Me ingresaron 60 mil del transporte", d).card)
        assertEquals(second, rest.obligationId)
        assistant.applyObligation(rest, assistant.save(rest, d))
        assertTrue(second in planning.observePaidObligations(month).first())
    }

    @Test
    fun reconoceElPagoFijoAunqueEsteMalEscrito() = runTest {
        val d = data(defaultName = "Nequi")
        val id = planning.saveObligation(null, "Transporte segunda quincena", Money.ofPesos(100_000), 30, isIncome = true, categoryId = null, accountId = null, active = true)
        val card = requireNotNull(assistant.reply("Me ingresaron 50 mil de la quincena del trasporte", d).card)
        assertEquals(id, card.obligationId)
    }

    @Test
    fun unMovimientoYaRegistradoSeUneAlIngresoFijo() = runTest {
        val d = data(defaultName = "Nequi")
        val month = java.time.YearMonth.of(2026, 11)
        val id = planning.saveObligation(null, "Transporte segunda quincena", Money.ofPesos(100_000), 30, isIncome = true, categoryId = null, accountId = null, active = true)
        val card = requireNotNull(assistant.reply("Me pagaron 50 mil", d).card).copy(obligationId = null)
        val txId = requireNotNull(assistant.save(card, d))

        val options = planning.linkableMovements(month, income = true)
        assertEquals(listOf(txId), options.map { it.id })
        planning.linkMovement(id, month, txId)

        assertEquals(Money.ofPesos(50_000), planning.observeObligationPartials(month).first()[id])
        assertEquals(Money.ofPesos(50_000), balance("Nequi")) // no se crea otro movimiento
        assertTrue(planning.linkableMovements(month, income = true).isEmpty())
    }
}
