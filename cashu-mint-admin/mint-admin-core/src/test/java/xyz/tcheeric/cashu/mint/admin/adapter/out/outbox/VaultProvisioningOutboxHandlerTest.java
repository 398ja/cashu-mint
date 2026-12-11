package xyz.tcheeric.cashu.mint.admin.adapter.out.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import xyz.tcheeric.cashu.mint.admin.application.port.out.ConfigurationSetRepository;
import xyz.tcheeric.cashu.mint.admin.application.port.out.MintLifecycleEvent;
import xyz.tcheeric.cashu.mint.admin.application.port.out.MintLifecycleEventPublisher;
import xyz.tcheeric.cashu.mint.admin.application.port.out.MintRepository;
import xyz.tcheeric.cashu.mint.admin.application.port.out.OperationalControlRepository.OperationalControlRecord;
import xyz.tcheeric.cashu.mint.admin.application.port.out.VaultProvisioningPort;
import xyz.tcheeric.cashu.mint.admin.domain.AuditMetadata;
import xyz.tcheeric.cashu.mint.admin.domain.ConfigurationRevisionId;
import xyz.tcheeric.cashu.mint.admin.domain.ConfigurationSet;
import xyz.tcheeric.cashu.mint.admin.domain.LifecycleState;
import xyz.tcheeric.cashu.mint.admin.domain.MintAggregate;
import xyz.tcheeric.cashu.mint.admin.domain.MintId;
import xyz.tcheeric.cashu.mint.admin.domain.NotificationPolicy;
import xyz.tcheeric.cashu.mint.admin.domain.OperatorAccount;
import xyz.tcheeric.cashu.mint.admin.domain.OutboxMessage;

class VaultProvisioningOutboxHandlerTest {

    private static final String MINT_ID_STR = "123e4567-e89b-12d3-a456-426614174000";
    private static final MintId MINT_ID = MintId.fromString(MINT_ID_STR);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2024-01-01T00:00:00Z"), ZoneOffset.UTC);

    private RecordingVaultPort vaultPort;
    private RecordingMintRepository mintRepository;
    private RecordingConfigSetRepository configSetRepository;
    private RecordingEventPublisher eventPublisher;
    private VaultProvisioningOutboxHandler handler;

    @BeforeEach
    void setUp() {
        vaultPort = new RecordingVaultPort();
        mintRepository = new RecordingMintRepository();
        configSetRepository = new RecordingConfigSetRepository();
        eventPublisher = new RecordingEventPublisher();
        controlRepository = new InMemoryOperationalControlRepository();
        handler = new VaultProvisioningOutboxHandler(vaultPort, mintRepository, configSetRepository,
            controlRepository, eventPublisher, new ObjectMapper(), CLOCK, 3);
    }

    @Test
    // Ensures successful vault provisioning transitions mint to PROVISIONED.
    void shouldProvisionVaultAndTransitionToProvisioned() {
        storeProvisioningMint();
        final OutboxMessage message = createdMessage(0);

        handler.handle(message);

        assertThat(vaultPort.provisionedMints).containsExactly(UUID.fromString(MINT_ID_STR));
        final MintAggregate saved = mintRepository.lastSaved;
        assertThat(saved.lifecycleState().value()).isEqualTo(LifecycleState.State.PROVISIONED);
        assertThat(eventPublisher.events).hasSize(1);
        assertThat(eventPublisher.events.getFirst().type())
            .isEqualTo(MintLifecycleEvent.MintLifecycleEventType.VAULT_PROVISIONED);
    }

    @Test
    // Ensures failed provisioning throws for retry when max retries not reached.
    void shouldThrowForRetryWhenProvisioningFails() {
        storeProvisioningMint();
        vaultPort.shouldFail = true;
        final OutboxMessage message = createdMessage(0);

        assertThatThrownBy(() -> handler.handle(message))
            .isInstanceOf(OutboxMessageHandlingException.class);

        assertThat(mintRepository.lastSaved).isNull();
        assertThat(eventPublisher.events).isEmpty();
    }

    @Test
    // Ensures permanent failure triggers compensation and PROVISION_FAILED state.
    void shouldCompensateAndFailAfterMaxRetries() {
        storeProvisioningMint();
        vaultPort.shouldFail = true;
        final OutboxMessage message = createdMessage(2);

        handler.handle(message);

        assertThat(vaultPort.compensatedMints).containsExactly(UUID.fromString(MINT_ID_STR));
        final MintAggregate saved = mintRepository.lastSaved;
        assertThat(saved.lifecycleState().value()).isEqualTo(LifecycleState.State.PROVISION_FAILED);
        assertThat(eventPublisher.events).hasSize(1);
        assertThat(eventPublisher.events.getFirst().type())
            .isEqualTo(MintLifecycleEvent.MintLifecycleEventType.VAULT_PROVISION_FAILED);
    }

    @Test
    // Ensures RETIRED events trigger vault archive.
    void shouldArchiveVaultOnRetired() {
        final OutboxMessage message = retiredMessage();

        handler.handle(message);

        assertThat(vaultPort.archivedMints).containsExactly(UUID.fromString(MINT_ID_STR));
    }

    @Test
    // Ensures non-CREATED/non-RETIRED events are ignored.
    void shouldIgnoreIrrelevantEventTypes() {
        final OutboxMessage message = messageWithType("VAULT_PROVISIONED", 0);

        handler.handle(message);

        assertThat(vaultPort.provisionedMints).isEmpty();
        assertThat(vaultPort.archivedMints).isEmpty();
        assertThat(eventPublisher.events).isEmpty();
    }

    @Test
    // Ensures unit and denominations are read from configuration.
    void shouldReadUnitFromConfiguration() {
        storeProvisioningMint();
        final AuditMetadata audit = new AuditMetadata("op", "config", CLOCK.instant());
        final ConfigurationSet config = new ConfigurationSet(ConfigurationRevisionId.of(1),
            Map.of("version.tag", "v1", "cashu.unit", "usd", "cashu.denominations", "1,4,16"),
            audit);
        configSetRepository.save(MINT_ID, config);
        final OutboxMessage message = createdMessage(0);

        handler.handle(message);

        assertThat(vaultPort.lastUnit).isEqualTo("usd");
        assertThat(vaultPort.lastDenominations).containsExactly(1, 4, 16);
    }

    @Test
    // Ensures a fee an operator configures is the fee the provisioned keyset carries.
    void shouldProvisionWithTheConfiguredInputFee() {
        storeProvisioningMint();
        storeConfiguration(Map.of("version.tag", "v1", "cashu.input_fee_ppk", "100"));

        handler.handle(createdMessage(0));

        assertThat(vaultPort.lastInputFeePpk).isEqualTo(100);
    }

    @Test
    // Ensures a mint with no configured fee charges nothing, which is what an unconfigured mint
    // did before fees existed and must keep doing.
    void shouldProvisionFreeOfChargeWhenNoFeeIsConfigured() {
        storeProvisioningMint();
        storeConfiguration(Map.of("version.tag", "v1", "cashu.unit", "sat"));

        handler.handle(createdMessage(0));

        assertThat(vaultPort.lastInputFeePpk).isZero();
    }

    @Test
    // Ensures a negative fee is refused rather than charged. A negative fee would pay the wallet
    // to spend, so it is treated as a misconfiguration and the mint provisions free of charge.
    void shouldIgnoreANegativeConfiguredFee() {
        storeProvisioningMint();
        storeConfiguration(Map.of("version.tag", "v1", "cashu.input_fee_ppk", "-1"));

        handler.handle(createdMessage(0));

        assertThat(vaultPort.lastInputFeePpk).isZero();
    }

    @Test
    // Ensures a fee that is not a number does not stop the mint being provisioned. An operator
    // typo should cost the fee, not the mint.
    void shouldIgnoreAMalformedConfiguredFee() {
        storeProvisioningMint();
        storeConfiguration(Map.of("version.tag", "v1", "cashu.input_fee_ppk", "free"));

        handler.handle(createdMessage(0));

        assertThat(vaultPort.lastInputFeePpk).isZero();
    }

    @Test
    // Ensures a rotation reads the fee afresh, which is how a fee change reaches wallets: ADR-0009
    // makes a fee change a rotation, so the replacement keyset must carry the new fee rather than
    // the one captured when the mint was first provisioned.
    void shouldRotateOntoTheNewlyConfiguredFee() {
        storeProvisioningMint();
        storeConfiguration(Map.of("version.tag", "v1", "cashu.input_fee_ppk", "100"));
        handler.handle(createdMessage(0));
        storeConfiguration(Map.of("version.tag", "v2", "cashu.input_fee_ppk", "250"));
        final String controlId = UUID.randomUUID().toString();
        controlRepository.create(new OperationalControlRecord(controlId, MINT_ID, UUID.randomUUID(),
            xyz.tcheeric.cashu.mint.admin.application.port.out.OperationalControlRepository.OperationalControlType.KEY_ROTATION,
            "KEY_ROTATION_INITIATED", CLOCK.instant(), "fee change", null));

        handler.handle(keysRotatedMessage(controlId, 0));

        assertThat(vaultPort.lastInputFeePpk).isEqualTo(250);
    }

    @Test
    // Ensures the fee a rotation applied is recorded in the audit trail, so an operator can tell
    // from the history what a keyset was charging without reading the vault.
    void shouldRecordTheFeeInTheRotationOutcome() {
        storeProvisioningMint();
        storeConfiguration(Map.of("version.tag", "v1", "cashu.input_fee_ppk", "250"));
        final String controlId = UUID.randomUUID().toString();
        controlRepository.create(new OperationalControlRecord(controlId, MINT_ID, UUID.randomUUID(),
            xyz.tcheeric.cashu.mint.admin.application.port.out.OperationalControlRepository.OperationalControlType.KEY_ROTATION,
            "KEY_ROTATION_INITIATED", CLOCK.instant(), "fee change", null));

        handler.handle(keysRotatedMessage(controlId, 0));

        assertThat(controlRepository.records.get(controlId).outcome()).contains("250");
    }

    @Test
    // The staging loop (imani-deploy#135 retry): a CREATED message still pending for a mint that
    // was decommissioned. Provisioning it re-put every archived key into Vault with a new
    // created_at and then failed on the terminal state, so the message was retried every ~16 min
    // forever. A decommissioned mint is not provisioned at all and the message completes.
    void shouldSkipProvisioningForADecommissionedMint() {
        storeMintIn(LifecycleState.State.DECOMMISSIONED);

        handler.handle(createdMessage(0));

        assertThat(vaultPort.provisionedMints).isEmpty();
        assertThat(vaultPort.compensatedMints).isEmpty();
        assertThat(mintRepository.lastSaved).isNull();
        assertThat(eventPublisher.events).isEmpty();
    }

    @Test
    // Same message after its retries were exhausted: it must still complete, not throw "Cannot
    // transition from DECOMMISSIONED to PROVISION_FAILED" and be rescheduled again.
    void shouldCompleteADecommissionedMintsMessageAfterRetriesAreExhausted() {
        storeMintIn(LifecycleState.State.DECOMMISSIONED);
        vaultPort.shouldFail = true;

        handler.handle(createdMessage(5));

        assertThat(vaultPort.provisionedMints).isEmpty();
        assertThat(mintRepository.lastSaved).isNull();
        assertThat(eventPublisher.events).isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = LifecycleState.State.class,
        names = {"PROVISIONED", "PROVISION_FAILED", "ACTIVE", "SUSPENDED", "DECOMMISSIONED"})
    // A CREATED message only means something while the mint is PROVISIONING. In any other state
    // the saga is over (or an operator owns the next step), so the message completes without
    // writing keys again, saving the mint or publishing an event. PROVISION_FAILED had the same
    // loop shape as DECOMMISSIONED: it cannot move to PROVISIONED, so a successful re-provision
    // threw and was retried forever.
    void shouldCompleteWithoutProvisioningWhenTheMintIsNotProvisioning(final LifecycleState.State state) {
        storeMintIn(state);

        handler.handle(createdMessage(0));

        assertThat(vaultPort.provisionedMints).isEmpty();
        assertThat(vaultPort.compensatedMints).isEmpty();
        assertThat(mintRepository.lastSaved).isNull();
        assertThat(eventPublisher.events).isEmpty();
    }

    @Test
    // A CREATED message for a mint the admin has no record of cannot be provisioned into a
    // lifecycle; it completes (with a warning) rather than writing keys for an unknown mint.
    void shouldCompleteWithoutProvisioningWhenTheMintIsUnknown() {
        handler.handle(createdMessage(0));

        assertThat(vaultPort.provisionedMints).isEmpty();
        assertThat(eventPublisher.events).isEmpty();
    }

    @Test
    // The mint is decommissioned while its last provisioning attempt is in flight. Marking it
    // PROVISION_FAILED is impossible from a terminal state; the handler must finish the message
    // rather than throw and loop.
    void shouldFinishWhenTheMintWasDecommissionedDuringTheLastAttempt() {
        storeProvisioningMint();
        vaultPort.shouldFail = true;
        vaultPort.duringProvision = () -> {
            final MintAggregate current = mintRepository.findById(MINT_ID).orElseThrow();
            mintRepository.save(current.decommission(new AuditMetadata("ops", "decommission", CLOCK.instant())));
            mintRepository.lastSaved = null;
        };

        handler.handle(createdMessage(2));

        assertThat(mintRepository.findById(MINT_ID).orElseThrow().lifecycleState().value())
            .isEqualTo(LifecycleState.State.DECOMMISSIONED);
        assertThat(mintRepository.lastSaved).isNull();
        assertThat(eventPublisher.events).isEmpty();
    }

    private void storeMintIn(final LifecycleState.State state) {
        storeProvisioningMint();
        final AuditMetadata audit = new AuditMetadata("ops", "transition", CLOCK.instant());
        MintAggregate aggregate = mintRepository.findById(MINT_ID).orElseThrow();
        aggregate = switch (state) {
            case PROVISIONING -> aggregate;
            case PROVISIONED -> aggregate.markProvisioned(audit);
            case PROVISION_FAILED -> aggregate.markProvisionFailed(audit);
            case ACTIVE -> aggregate.markProvisioned(audit).activate(audit);
            case SUSPENDED -> aggregate.markProvisioned(audit).activate(audit).suspend(audit);
            case DECOMMISSIONED -> aggregate.decommission(audit);
        };
        mintRepository.save(aggregate);
        mintRepository.lastSaved = null;
    }

    private void storeConfiguration(final Map<String, String> parameters) {
        configSetRepository.save(MINT_ID, new ConfigurationSet(ConfigurationRevisionId.of(1),
            parameters, new AuditMetadata("op", "config", CLOCK.instant())));
    }

    @Test
    // Ensures KEYS_ROTATED events actually rotate the vault keyset and record the outcome.
    void shouldRotateVaultKeysetOnKeysRotated() {
        storeProvisioningMint();
        final String controlId = UUID.randomUUID().toString();
        controlRepository.create(new OperationalControlRecord(controlId, MINT_ID, UUID.randomUUID(),
            xyz.tcheeric.cashu.mint.admin.application.port.out.OperationalControlRepository.OperationalControlType.KEY_ROTATION,
            "KEY_ROTATION_INITIATED", CLOCK.instant(), "compromise", null));

        handler.handle(keysRotatedMessage(controlId, 0));

        assertThat(vaultPort.rotations).containsExactly(controlId);
        final OperationalControlRecord updated = controlRepository.records.get(controlId);
        assertThat(updated.status()).isEqualTo("KEY_ROTATION_COMPLETED");
        // Both keyset ids belong in the audit trail so the key history is reconstructable.
        assertThat(updated.outcome()).contains("newkeyset-" + controlId).contains("oldkeyset");
    }

    @Test
    // Ensures a legacy mint whose stored denominations are not powers of two is not provisioned,
    // fails with a coded error naming the PUT fix path, and is left PROVISIONING for a later retry.
    void shouldRefuseToProvisionALegacyNonPowerOfTwoDenominationList() {
        storeProvisioningMint();
        storeConfiguration(Map.of("version.tag", "v1", "cashu.denominations", "1,2,4016"));

        assertThatThrownBy(() -> handler.handle(createdMessage(0)))
            .isInstanceOf(InvalidDenominationsConfigurationException.class)
            .hasMessageContaining(InvalidDenominationsConfigurationException.CODE)
            .hasMessageContaining("PUT /admin/lifecycle/mints/");
        assertThat(vaultPort.provisionedMints).isEmpty();
        assertThat(mintRepository.findById(MINT_ID).orElseThrow().lifecycleState().value())
            .isEqualTo(LifecycleState.State.PROVISIONING);
    }

    @Test
    // Ensures provisioning succeeds on retry once the operator has stored a corrected list.
    void shouldProvisionOnceTheDenominationListIsCorrected() {
        storeProvisioningMint();
        storeConfiguration(Map.of("version.tag", "v1", "cashu.denominations", "1,2,4016"));
        assertThatThrownBy(() -> handler.handle(createdMessage(0)))
            .isInstanceOf(InvalidDenominationsConfigurationException.class);
        storeConfiguration(Map.of("version.tag", "v2", "cashu.denominations", "1,2,4096"));

        handler.handle(createdMessage(1));

        assertThat(vaultPort.lastDenominations).containsExactly(1, 2, 4096);
    }

    @Test
    // Ensures a rotation of a legacy mint with an invalid list is recorded as failed with the coded
    // error and completed, rather than retried as a poison message, and no keyset is derived.
    void shouldRecordACodedFailureWhenRotatingALegacyInvalidDenominationList() {
        storeProvisioningMint();
        storeConfiguration(Map.of("version.tag", "v1", "cashu.denominations", "1,1,2"));
        final String controlId = UUID.randomUUID().toString();
        controlRepository.create(new OperationalControlRecord(controlId, MINT_ID, UUID.randomUUID(),
            xyz.tcheeric.cashu.mint.admin.application.port.out.OperationalControlRepository.OperationalControlType.KEY_ROTATION,
            "KEY_ROTATION_INITIATED", CLOCK.instant(), "routine", null));

        handler.handle(keysRotatedMessage(controlId, 0));

        assertThat(controlRepository.records.get(controlId).status()).isEqualTo("KEY_ROTATION_FAILED");
        assertThat(controlRepository.records.get(controlId).outcome())
            .contains(InvalidDenominationsConfigurationException.CODE);
        assertThat(vaultPort.lastDenominations).isNull();
    }

    @Test
    // Ensures a rotation that exhausts its retries is recorded as failed rather than lost.
    void shouldRecordFailureWhenRotationExhaustsRetries() {
        storeProvisioningMint();
        final String controlId = UUID.randomUUID().toString();
        controlRepository.create(new OperationalControlRecord(controlId, MINT_ID, UUID.randomUUID(),
            xyz.tcheeric.cashu.mint.admin.application.port.out.OperationalControlRepository.OperationalControlType.KEY_ROTATION,
            "KEY_ROTATION_INITIATED", CLOCK.instant(), "compromise", null));
        vaultPort.shouldFail = true;

        handler.handle(keysRotatedMessage(controlId, 2));

        assertThat(controlRepository.records.get(controlId).status()).isEqualTo("KEY_ROTATION_FAILED");
    }

    @Test
    // Ensures a rotation without its control id is rejected rather than guessed at.
    void shouldRejectRotationMissingControlId() {
        storeProvisioningMint();
        assertThatThrownBy(() -> handler.handle(messageWithType("KEYS_ROTATED", 0)))
            .isInstanceOf(OutboxMessageHandlingException.class);
    }

    private OutboxMessage keysRotatedMessage(final String controlId, final int attempts) {
        final String payload = "{\"mintId\":\"" + MINT_ID_STR
            + "\",\"versionTag\":\"v1\",\"currentState\":\"PROVISIONING\",\"configurationRevision\":1}";
        return new OutboxMessage(UUID.randomUUID(), MINT_ID, "MintAggregate", "KEYS_ROTATED", payload,
            Map.of("controlId", controlId), Instant.now(), Instant.now(), null, null, attempts);
    }

    private void storeProvisioningMint() {
        final AuditMetadata audit = new AuditMetadata("operator", "Mint created", CLOCK.instant());
        final ConfigurationSet config = new ConfigurationSet(ConfigurationRevisionId.of(1),
            Map.of("version.tag", "v1"), audit);
        final OperatorAccount operator = new OperatorAccount(UUID.randomUUID(), "Operator",
            Set.of("MINT_ADMIN"), audit);
        final NotificationPolicy policy = new NotificationPolicy(true, false, Duration.ofMinutes(5), audit);
        final MintAggregate aggregate = MintAggregate.create(MINT_ID, config, operator, policy, audit);
        mintRepository.save(aggregate);
        mintRepository.lastSaved = null;
    }

    private OutboxMessage createdMessage(final int attempts) {
        return messageWithType("CREATED", attempts);
    }

    private OutboxMessage retiredMessage() {
        return messageWithType("RETIRED", 0);
    }

    private OutboxMessage messageWithType(final String type, final int attempts) {
        final String payload = "{\"mintId\":\"" + MINT_ID_STR + "\",\"type\":\"" + type
            + "\",\"versionTag\":\"v1\",\"currentState\":\"PROVISIONING\",\"configurationRevision\":1}";
        return new OutboxMessage(UUID.randomUUID(), MINT_ID, "MintAggregate", type, payload,
            Map.of(), Instant.now(), Instant.now(), null, null, attempts);
    }

    private InMemoryOperationalControlRepository controlRepository;

    /** Minimal in-memory control store so rotation outcomes can be asserted. */
    private static final class InMemoryOperationalControlRepository
            implements xyz.tcheeric.cashu.mint.admin.application.port.out.OperationalControlRepository {
        final Map<String, OperationalControlRecord> records = new java.util.concurrent.ConcurrentHashMap<>();

        @Override
        public void create(final OperationalControlRecord control) {
            records.put(control.controlId(), control);
        }

        @Override
        public void update(final OperationalControlRecord control) {
            records.put(control.controlId(), control);
        }

        @Override
        public java.util.Optional<OperationalControlRecord> findActiveMaintenanceByMintId(
                final xyz.tcheeric.cashu.mint.admin.domain.MintId mintId) {
            return java.util.Optional.empty();
        }

        @Override
        public List<OperationalControlRecord> findByMintId(
                final xyz.tcheeric.cashu.mint.admin.domain.MintId mintId) {
            return List.copyOf(records.values());
        }

        @Override
        public java.util.Optional<OperationalControlRecord> findById(final String controlId) {
            return java.util.Optional.ofNullable(records.get(controlId));
        }
    }

    private static final class RecordingVaultPort implements VaultProvisioningPort {
        final List<UUID> provisionedMints = new ArrayList<>();
        final List<UUID> archivedMints = new ArrayList<>();
        final List<UUID> compensatedMints = new ArrayList<>();
        boolean shouldFail = false;
        Runnable duringProvision;
        String lastUnit;
        List<Integer> lastDenominations;

        final List<String> rotations = new ArrayList<>();
        int lastInputFeePpk;

        @Override
        public RotationResult rotate(final UUID mintId, final String unit,
                                     final List<Integer> denominations, final String rotationId,
                                     final int inputFeePpk) {
            if (shouldFail) throw new RuntimeException("vault unavailable");
            rotations.add(rotationId);
            lastUnit = unit;
            lastDenominations = denominations;
            lastInputFeePpk = inputFeePpk;
            return new RotationResult("newkeyset-" + rotationId, List.of("oldkeyset"));
        }

        @Override
        public void provision(final UUID mintId, final String unit, final List<Integer> denominations,
                              final int inputFeePpk) {
            if (duringProvision != null) duringProvision.run();
            if (shouldFail) throw new RuntimeException("vault unavailable");
            provisionedMints.add(mintId);
            lastUnit = unit;
            lastDenominations = denominations;
            lastInputFeePpk = inputFeePpk;
        }

        @Override
        public boolean isProvisioned(final UUID mintId) {
            return provisionedMints.contains(mintId);
        }

        @Override
        public void archive(final UUID mintId) {
            archivedMints.add(mintId);
        }

        @Override
        public void compensate(final UUID mintId) {
            compensatedMints.add(mintId);
        }
    }

    private static final class RecordingMintRepository implements MintRepository {
        private final Map<MintId, MintAggregate> storage = new HashMap<>();
        MintAggregate lastSaved;

        @Override
        public void save(final MintAggregate aggregate) {
            storage.put(aggregate.mintId(), aggregate);
            lastSaved = aggregate;
        }

        @Override
        public Optional<MintAggregate> findById(final MintId mintId) {
            return Optional.ofNullable(storage.get(mintId));
        }

        @Override
        public List<MintAggregate> findAll() {
            return new ArrayList<>(storage.values());
        }

        @Override
        public boolean existsActiveByUnit(final String unit, final MintId excludeMintId) {
            return false;
        }
    }

    private static final class RecordingConfigSetRepository implements ConfigurationSetRepository {
        private final Map<MintId, Map<ConfigurationRevisionId, ConfigurationSet>> data = new HashMap<>();

        @Override
        public void save(final MintId mintId, final ConfigurationSet configurationSet) {
            data.computeIfAbsent(mintId, k -> new HashMap<>())
                .put(configurationSet.revisionId(), configurationSet);
        }

        @Override
        public Optional<ConfigurationSet> findByRevision(final MintId mintId,
                                                          final ConfigurationRevisionId revisionId) {
            return Optional.ofNullable(data.getOrDefault(mintId, Map.of()).get(revisionId));
        }

        @Override
        public List<ConfigurationSet> findByMintId(final MintId mintId) {
            return data.getOrDefault(mintId, Map.of()).values().stream()
                .sorted(Comparator.comparing(ConfigurationSet::revisionId))
                .toList();
        }
    }

    private static final class RecordingEventPublisher implements MintLifecycleEventPublisher {
        final List<MintLifecycleEvent> events = new ArrayList<>();

        @Override
        public void publish(final MintLifecycleEvent event) {
            events.add(event);
        }
    }
}
