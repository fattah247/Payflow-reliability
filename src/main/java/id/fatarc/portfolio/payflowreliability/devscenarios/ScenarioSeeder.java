package id.fatarc.portfolio.payflowreliability.devscenarios;

import id.fatarc.portfolio.payflowreliability.bank.BankStatementImportService;
import id.fatarc.portfolio.payflowreliability.banksim.BankFaults;
import id.fatarc.portfolio.payflowreliability.banksim.BankSimulator;
import id.fatarc.portfolio.payflowreliability.merchant.MerchantRepository;
import id.fatarc.portfolio.payflowreliability.merchant.MerchantService;
import id.fatarc.portfolio.payflowreliability.merchant.dto.RegisterMerchantRequest;
import id.fatarc.portfolio.payflowreliability.merchantsim.MerchantSimulator;
import id.fatarc.portfolio.payflowreliability.notification.MerchantWebhookDispatcher;
import id.fatarc.portfolio.payflowreliability.notification.WebhookEndpointService;
import id.fatarc.portfolio.payflowreliability.outbox.OutboxCommand;
import id.fatarc.portfolio.payflowreliability.outbox.OutboxCommandRepository;
import id.fatarc.portfolio.payflowreliability.outbox.OutboxWorker;
import id.fatarc.portfolio.payflowreliability.payment.PaymentIntent;
import id.fatarc.portfolio.payflowreliability.payment.PaymentIntentRepository;
import id.fatarc.portfolio.payflowreliability.payment.PaymentIntentService;
import id.fatarc.portfolio.payflowreliability.payment.PaymentTransaction;
import id.fatarc.portfolio.payflowreliability.payment.PaymentTransactionRepository;
import id.fatarc.portfolio.payflowreliability.payment.ProviderStatus;
import id.fatarc.portfolio.payflowreliability.payment.ProviderWebhookService;
import id.fatarc.portfolio.payflowreliability.payment.dto.CreatePaymentIntentRequest;
import id.fatarc.portfolio.payflowreliability.payment.dto.ProviderWebhookRequest;
import id.fatarc.portfolio.payflowreliability.provider.LocalServer;
import id.fatarc.portfolio.payflowreliability.providersim.ProviderSimulator;
import id.fatarc.portfolio.payflowreliability.providersim.SimWebhookDispatcher;
import id.fatarc.portfolio.payflowreliability.reconciliation.ReconciliationService;
import id.fatarc.portfolio.payflowreliability.reconciliation.ThreeWayReconciliationService;
import id.fatarc.portfolio.payflowreliability.reconciliation.dto.ReconciliationReportRequest;
import id.fatarc.portfolio.payflowreliability.refund.RefundService;
import id.fatarc.portfolio.payflowreliability.refund.dto.CreateRefundRequest;
import id.fatarc.portfolio.payflowreliability.security.Caller;
import id.fatarc.portfolio.payflowreliability.settlement.SettlementBatch;
import id.fatarc.portfolio.payflowreliability.settlement.SettlementBatchRepository;
import id.fatarc.portfolio.payflowreliability.settlement.SettlementService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Seeds the situations payflow-ops-agent is tested against, one merchant per scenario so each can be read on its own
 * ({@code merchantId} narrows money at risk, events and attempts). Local only: the profile {@code dev-scenarios}
 * switches it on, {@link DevScenarioGuard} refuses production profiles and real providers or banks, and
 * application-dev-scenarios.yml turns the background workers off so every scenario stays as seeded until someone acts.
 *
 * <p>Everything goes through the real services and simulators (signed provider webhooks over HTTP, the outbox, bank
 * statements, merchant webhooks), except three deliberate breakages done in SQL and named as such: a deleted ledger
 * journal, a provider call backdated as if its worker died two hours ago, and webhook retries made due at once instead
 * of after their backoff. Runs once per database: an existing scenario merchant means it was seeded already.
 *
 * <p>See docs/dev-scenarios.md for what each scenario should make an investigator find.
 */
@Component
@Profile("dev-scenarios")
public class ScenarioSeeder {
    private static final Logger log = LoggerFactory.getLogger(ScenarioSeeder.class);
    static final Caller SEEDER = Caller.system("dev-scenarios");
    static final String CURRENCY = "IDR";
    static final String FAILING_SHOP = "scn-failing-shop";

    private final MerchantService merchantService;
    private final MerchantRepository merchantRepository;
    private final PaymentIntentService paymentIntentService;
    private final PaymentIntentRepository paymentIntentRepository;
    private final PaymentTransactionRepository transactionRepository;
    private final ProviderSimulator providerSimulator;
    private final SimWebhookDispatcher providerWebhooks;
    private final ProviderWebhookService providerWebhookService;
    private final SettlementService settlementService;
    private final SettlementBatchRepository settlementBatches;
    private final OutboxWorker outboxWorker;
    private final OutboxCommandRepository outboxRepository;
    private final BankSimulator bankSimulator;
    private final BankFaults bankFaults;
    private final BankStatementImportService statementImport;
    private final ReconciliationService reconciliationService;
    private final ThreeWayReconciliationService threeWayReconciliation;
    private final RefundService refundService;
    private final WebhookEndpointService webhookEndpoints;
    private final MerchantSimulator merchantSimulator;
    private final MerchantWebhookDispatcher merchantWebhooks;
    private final LocalServer localServer;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final Clock clock;
    private final boolean runOnStartup;

    public ScenarioSeeder(Environment environment, MerchantService merchantService, MerchantRepository merchantRepository,
                          PaymentIntentService paymentIntentService, PaymentIntentRepository paymentIntentRepository,
                          PaymentTransactionRepository transactionRepository, ProviderSimulator providerSimulator,
                          SimWebhookDispatcher providerWebhooks, ProviderWebhookService providerWebhookService,
                          SettlementService settlementService, SettlementBatchRepository settlementBatches,
                          OutboxWorker outboxWorker, OutboxCommandRepository outboxRepository,
                          BankSimulator bankSimulator, BankFaults bankFaults, BankStatementImportService statementImport,
                          ReconciliationService reconciliationService, ThreeWayReconciliationService threeWayReconciliation,
                          RefundService refundService, WebhookEndpointService webhookEndpoints, MerchantSimulator merchantSimulator,
                          MerchantWebhookDispatcher merchantWebhooks, LocalServer localServer, JdbcTemplate jdbc,
                          PlatformTransactionManager transactionManager, Clock clock,
                          @Value("${payflow.dev-scenarios.run-on-startup:true}") boolean runOnStartup) {
        DevScenarioGuard.check(environment);
        this.merchantService = merchantService;
        this.merchantRepository = merchantRepository;
        this.paymentIntentService = paymentIntentService;
        this.paymentIntentRepository = paymentIntentRepository;
        this.transactionRepository = transactionRepository;
        this.providerSimulator = providerSimulator;
        this.providerWebhooks = providerWebhooks;
        this.providerWebhookService = providerWebhookService;
        this.settlementService = settlementService;
        this.settlementBatches = settlementBatches;
        this.outboxWorker = outboxWorker;
        this.outboxRepository = outboxRepository;
        this.bankSimulator = bankSimulator;
        this.bankFaults = bankFaults;
        this.statementImport = statementImport;
        this.reconciliationService = reconciliationService;
        this.threeWayReconciliation = threeWayReconciliation;
        this.refundService = refundService;
        this.webhookEndpoints = webhookEndpoints;
        this.merchantSimulator = merchantSimulator;
        this.merchantWebhooks = merchantWebhooks;
        this.localServer = localServer;
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
        this.runOnStartup = runOnStartup;
    }

    /**
     * One seeded situation.
     *
     * @param expect what an investigator (or the agent) should conclude, in a sentence
     */
    public record Scenario(String name, String merchantId, String merchantReference, UUID paymentIntentId, String expect) {
    }

    /** Waits for the web server: provider and merchant webhooks travel over real HTTP to this application. */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (runOnStartup) {
            seed();
        }
    }

    /** Seeds every scenario, or nothing if this database was seeded before. Returns what was seeded. */
    public synchronized List<Scenario> seed() {
        if (merchantRepository.existsById(Merchants.HEALTHY)) {
            log.info("Dev scenarios already seeded in this database; nothing to do.");
            return List.of();
        }
        List<Scenario> scenarios = new ArrayList<>();
        Merchants.ALL.forEach(merchantId -> merchantService.register(new RegisterMerchantRequest(merchantId, "Scenario " + merchantId), SEEDER));

        // Two payouts that differ only in what the bank does with them: one lands, one never shows up.
        PaymentIntent healthy = paid(Merchants.HEALTHY, "SCN-HEALTHY-1", "150000");
        PaymentIntent unbanked = paid(Merchants.MISSING_BANK_LINE, "SCN-NO-BANK-LINE-1", "120000");
        SettlementBatch healthyBatch = settlementService.createBatch(Merchants.HEALTHY, CURRENCY, SEEDER);
        drainOutbox();
        bankFaults.inject(BankFaults.Mode.DROP_CREDIT, 1, null, null);
        SettlementBatch unbankedBatch = settlementService.createBatch(Merchants.MISSING_BANK_LINE, CURRENCY, SEEDER);
        drainOutbox();
        bankFaults.clear();
        // The provider accepted both payouts above, which fixed the date each credit is expected in the bank.
        LocalDate lastValueDate = settlementBatches.findAllById(List.of(healthyBatch.getId(), unbankedBatch.getId())).stream()
                .map(SettlementBatch::getExpectedValueDate).max(Comparator.naturalOrder()).orElseThrow();
        // Past the matching window, so a credit that has not arrived by then is a break rather than "maybe tomorrow".
        bankSimulator.closeDays(CURRENCY, lastValueDate.plusDays(2));
        statementImport.pull(SEEDER.name());
        reconciliationService.importReport(new ReconciliationReportRequest(List.of(reportRow(healthy), reportRow(unbanked))), SEEDER);
        threeWayReconciliation.run(SEEDER.name());
        scenarios.add(new Scenario("healthy-settled-payment", Merchants.HEALTHY, "SCN-HEALTHY-1", healthy.getId(),
                "RECONCILED: captured, paid out, matched by the provider's report and landed in the bank. Nothing to do."));
        scenarios.add(new Scenario("missing-bank-statement-line", Merchants.MISSING_BANK_LINE, "SCN-NO-BANK-LINE-1",
                unbanked.getId(), "SETTLED and matched by the provider, but the payout's bank credit never arrived: an open"
                + " MISSING_CREDIT break owned by treasury."));

        scenarios.add(duplicateRetry());
        scenarios.add(unknownOutcome());
        scenarios.add(missingLedgerEntry());
        scenarios.add(failingWebhookEndpoint());
        // Last: draining the outbox for the scenarios above would otherwise run this provider call too.
        scenarios.add(stuckOutboxCommand());

        scenarios.forEach(scenario -> log.info("Dev scenario {} merchant={} reference={} paymentIntentId={}: {}",
                scenario.name(), scenario.merchantId(), scenario.merchantReference(), scenario.paymentIntentId(), scenario.expect()));
        return scenarios;
    }

    private Scenario duplicateRetry() {
        String reference = "SCN-DUP-RETRY-1";
        CreatePaymentIntentRequest order = new CreatePaymentIntentRequest(null, reference, new BigDecimal("75000"), CURRENCY);
        Caller shop = Caller.merchant(Merchants.DUPLICATE_RETRY);
        PaymentIntent intent = paymentIntentService.create(order, "scn-dup-create-1", shop).intent();
        // The shop timed out and sent the same request with the same key: the same payment comes back.
        paymentIntentService.create(order, "scn-dup-create-1", shop);
        pay(paymentIntentService.start(intent.getId(), shop), "75000");
        CreateRefundRequest refund = new CreateRefundRequest(new BigDecimal("25000"), "Customer returned one item");
        refundService.requestRefund(intent.getId(), refund, "scn-dup-refund-1", shop);
        refundService.requestRefund(intent.getId(), refund, "scn-dup-refund-1", shop);
        drainOutbox();
        return new Scenario("duplicate-retry-same-idempotency-key", Merchants.DUPLICATE_RETRY, reference, intent.getId(),
                "Creation and refund were each sent twice with the same key: one payment, one refund of 25000, one"
                        + " provider call. The replays are in the audit trail; nothing was charged or refunded twice.");
    }

    private Scenario unknownOutcome() {
        String reference = "SCN-UNKNOWN-OUTCOME-1";
        PaymentIntent intent = paid(Merchants.UNKNOWN_OUTCOME, reference, "98000");
        PaymentTransaction transaction = transactionOf(intent);
        // The provider now says FAILED for a payment it reported captured: was the customer charged or not?
        providerWebhookService.process(new ProviderWebhookRequest("scn-evt-contradiction-1", transaction.getProviderTransactionId(),
                intent.getId(), ProviderStatus.FAILED, new BigDecimal("98000"), CURRENCY));
        return new Scenario("unknown-outcome-needs-reversal", Merchants.UNKNOWN_OUTCOME, reference, intent.getId(),
                "MANUAL_REVIEW, held from SUCCESS after a FAILED event contradicted the capture. The open case allows"
                        + " REQUIRE_REVERSAL: propose it with POST /api/payment-intents/{id}/reversal-requests; an operator approves.");
    }

    private Scenario missingLedgerEntry() {
        String reference = "SCN-LEDGER-GAP-1";
        PaymentIntent intent = paid(Merchants.MISSING_LEDGER_ENTRY, reference, "64000");
        transactions.executeWithoutResult(status -> {
            if (isPostgres()) {
                // Journals are append-only in PostgreSQL; this is the documented maintenance bypass, used here on purpose.
                jdbc.execute("set local payflow.evidence_maintenance = 'on'");
            }
            jdbc.update("delete from ledger_postings where journal_id in (select id from ledger_journals"
                    + " where payment_intent_id = ? and journal_type = 'CAPTURE')", intent.getId());
            jdbc.update("delete from ledger_journals where payment_intent_id = ? and journal_type = 'CAPTURE'", intent.getId());
        });
        return new Scenario("missing-ledger-entry", Merchants.MISSING_LEDGER_ENTRY, reference, intent.getId(),
                "SUCCESS with no CAPTURE journal: the books no longer agree with the payment. The ledger invariant check"
                        + " (GET /api/ledger/invariants) reports it; the fix is a human-posted correction, not a retry.");
    }

    private Scenario failingWebhookEndpoint() {
        String url = localServer.baseUrl() + "/merchant-sim/v1/shops/" + FAILING_SHOP + "/webhooks";
        WebhookEndpointService.Registration registration = webhookEndpoints.register(Merchants.FAILING_WEBHOOK, url, SEEDER.name());
        merchantSimulator.setSecret(FAILING_SHOP, registration.secret());
        // Every delivery answers 500 until this process restarts (the shop's server is broken, not ours).
        merchantSimulator.inject(FAILING_SHOP, 10_000, 500, 0, 0);
        String reference = "SCN-WEBHOOK-FAIL-1";
        PaymentIntent intent = paid(Merchants.FAILING_WEBHOOK, reference, "52000");
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (attempt > 1) {
                // Time passes: the retries are made due now instead of after their backoff.
                jdbc.update("update merchant_events set next_attempt_at = ? where merchant_id = ? and status = 'PENDING'",
                        Timestamp.from(clock.instant()), Merchants.FAILING_WEBHOOK);
            }
            merchantWebhooks.runOnce();
        }
        return new Scenario("failing-webhook-endpoint", Merchants.FAILING_WEBHOOK, reference, intent.getId(),
                "The payment is fine (SUCCESS), but the shop's endpoint answered HTTP 500 to every delivery: three"
                        + " attempts per event in GET /api/webhook-attempts, events still PENDING. The shop must fix its server.");
    }

    private Scenario stuckOutboxCommand() {
        String reference = "SCN-STUCK-OUTBOX-1";
        PaymentIntent intent = paid(Merchants.STUCK_OUTBOX, reference, "88000");
        refundService.requestRefund(intent.getId(), new CreateRefundRequest(new BigDecimal("88000"), "Order cancelled"),
                "scn-stuck-refund-1", Caller.merchant(Merchants.STUCK_OUTBOX));
        OutboxCommand command = outboxRepository.findByPaymentIntentIdOrderByCreatedAtAsc(intent.getId()).getFirst();
        Instant queued = clock.instant().minus(Duration.ofHours(2));
        // As if a worker claimed it two hours ago and died before sending: due ever since, and nobody has picked it up.
        jdbc.update("update outbox_commands set created_at = ?, next_attempt_at = ?, lease_owner = ?, lease_until = ? where id = ?",
                Timestamp.from(queued), Timestamp.from(queued), "worker-crashed", Timestamp.from(queued.plusSeconds(30)),
                command.getId());
        return new Scenario("stuck-outbox-command", Merchants.STUCK_OUTBOX, reference, intent.getId(),
                "A full refund queued two hours ago is still PENDING: its worker's lease expired and no worker is running."
                        + " The refund is REQUESTED and no money has moved; running the outbox would send it.");
    }

    private PaymentIntent paid(String merchantId, String reference, String amount) {
        Caller shop = Caller.merchant(merchantId);
        PaymentIntent intent = paymentIntentService.create(new CreatePaymentIntentRequest(null, reference, new BigDecimal(amount),
                CURRENCY), "scn-create-" + reference.toLowerCase(Locale.ROOT), shop).intent();
        return pay(paymentIntentService.start(intent.getId(), shop), amount);
    }

    /** The customer pays at the provider simulator; its signed webhook arrives over HTTP. */
    private PaymentIntent pay(PaymentIntent started, String amount) {
        providerSimulator.pay(started.getId(), new BigDecimal(amount), CURRENCY, null);
        for (int round = 0; round < 20 && providerWebhooks.runOnce() > 0; round++) {
            // keep going until every due webhook is delivered
        }
        return paymentIntentRepository.findById(started.getId()).orElseThrow();
    }

    private void drainOutbox() {
        for (int round = 0; round < 20 && outboxWorker.runOnce() > 0; round++) {
            // keep going until nothing is due
        }
    }

    private PaymentTransaction transactionOf(PaymentIntent intent) {
        return transactionRepository.findByPaymentIntentIdOrderByCreatedAtAsc(intent.getId()).getFirst();
    }

    private ReconciliationReportRequest.Row reportRow(PaymentIntent intent) {
        PaymentTransaction transaction = transactionOf(intent);
        return new ReconciliationReportRequest.Row(transaction.getProviderTransactionId(), intent.getAmount(), CURRENCY,
                ProviderStatus.SUCCESS, transaction.getSettledOn());
    }

    private boolean isPostgres() {
        return Boolean.TRUE.equals(jdbc.execute((Connection connection) ->
                connection.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT).contains("postgres")));
    }

    /** One merchant per scenario. */
    static final class Merchants {
        static final String HEALTHY = "scn-healthy";
        static final String MISSING_BANK_LINE = "scn-missing-bank-line";
        static final String DUPLICATE_RETRY = "scn-duplicate-retry";
        static final String UNKNOWN_OUTCOME = "scn-unknown-outcome";
        static final String MISSING_LEDGER_ENTRY = "scn-missing-ledger";
        static final String FAILING_WEBHOOK = "scn-failing-webhook";
        static final String STUCK_OUTBOX = "scn-stuck-outbox";
        static final List<String> ALL = List.of(HEALTHY, MISSING_BANK_LINE, DUPLICATE_RETRY, UNKNOWN_OUTCOME,
                MISSING_LEDGER_ENTRY, FAILING_WEBHOOK, STUCK_OUTBOX);

        private Merchants() {
        }
    }
}
