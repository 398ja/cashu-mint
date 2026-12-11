package xyz.tcheeric.cashu.mint.admin.adapter.out.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import xyz.tcheeric.cashu.mint.admin.application.port.out.ConfigurationSetRepository;
import xyz.tcheeric.cashu.mint.admin.application.port.out.MintLifecycleEvent;
import xyz.tcheeric.cashu.mint.admin.application.port.out.MintLifecycleEventPublisher;
import xyz.tcheeric.cashu.mint.admin.application.port.out.MintRepository;
import xyz.tcheeric.cashu.mint.admin.application.port.out.OperationalControlRepository;
import xyz.tcheeric.cashu.mint.admin.application.port.out.VaultProvisioningPort;
import xyz.tcheeric.cashu.mint.admin.application.service.ExecuteOperationalControlsInteractor;
import xyz.tcheeric.cashu.mint.admin.domain.AuditMetadata;
import xyz.tcheeric.cashu.mint.admin.domain.ConfigurationSet;
import xyz.tcheeric.cashu.mint.admin.domain.Denominations;
import xyz.tcheeric.cashu.mint.admin.domain.LifecycleState;
import xyz.tcheeric.cashu.mint.admin.domain.MintAggregate;
import xyz.tcheeric.cashu.mint.admin.domain.MintId;
import xyz.tcheeric.cashu.mint.admin.domain.OutboxMessage;

/**
 * Handles outbox messages related to vault provisioning as part of the create-mint saga.
 * <p>
 * On {@code CREATED}: provisions the vault and transitions to {@code PROVISIONED} or
 * {@code PROVISION_FAILED} after exhausting retries.
 * On {@code RETIRED}: archives the vault keyset.
 */
public class VaultProvisioningOutboxHandler implements OutboxMessageHandler {

    private static final Logger log = LoggerFactory.getLogger(VaultProvisioningOutboxHandler.class);
    private static final String DEFAULT_UNIT = "sat";
    /**
     * Powers of two from 1 to 2^23, which is the smallest ladder that reaches the mint's own
     * per-operation amount cap.
     *
     * <p><b>A ladder that stops below the amounts being signed is not a smaller ladder, it is a
     * different cost curve.</b> A greedy largest-first split uses the top denomination
     * repeatedly once the amount outgrows it, so proof count stops tracking the amount's
     * POPCOUNT and starts scaling LINEARLY with its magnitude. Against the old 1..1024 ladder
     * that turned a EUR 25.00 sale (33,246 sat) into 39 proofs rather than 8, and a EUR 1000
     * sale into 1,302 — which is how a token size ceiling came to refuse ordinary trade
     * (398ja/imani-gateway-portal#43).
     *
     * <p>2^23 = 8,388,608 is the largest power of two at or below the 10,000,000 sat cap staging
     * sets (imani-deploy#59). Reaching the cap is the property that matters: every amount the
     * mint will ever sign is then representable in at most 24 proofs, and the curve is flat
     * across the whole range instead of degrading at the top of it.
     *
     * <p>Twenty-four keys rather than eight costs three times the key material per keyset, which
     * is a fixed and small cost — keys are generated once per rotation — against a proof count
     * that was otherwise unbounded in the amount.
     */
    private static final List<Integer> DEFAULT_DENOMINATIONS = List.of(
        1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 1024,
        2048, 4096, 8192, 16384, 32768, 65536, 131072, 262144, 524288,
        1048576, 2097152, 4194304, 8388608);

    /**
     * Fees are off unless an operator configures one, so a mint that says nothing about
     * fees behaves exactly as it did before fees existed. Turning fees on by default
     * would start charging every wallet that had not been told to expect it.
     */
    private static final int DEFAULT_INPUT_FEE_PPK = 0;

    private static final String CONFIG_UNIT = "cashu.unit";
    private static final String CONFIG_DENOMINATIONS = "cashu.denominations";
    private static final String CONFIG_INPUT_FEE_PPK = "cashu.input_fee_ppk";

    private static final String KEYS_ROTATED_EVENT = ExecuteOperationalControlsInteractor.KEYS_ROTATED_EVENT;
    private static final String CONTROL_ID_ATTRIBUTE = ExecuteOperationalControlsInteractor.CONTROL_ID_ATTRIBUTE;

    private final VaultProvisioningPort vaultPort;
    private final OperationalControlRepository operationalControlRepository;
    private final MintRepository mintRepository;
    private final ConfigurationSetRepository configurationSetRepository;
    private final MintLifecycleEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final int maxRetries;

    public VaultProvisioningOutboxHandler(final VaultProvisioningPort vaultPort,
                                          final MintRepository mintRepository,
                                          final ConfigurationSetRepository configurationSetRepository,
                                          final OperationalControlRepository operationalControlRepository,
                                          final MintLifecycleEventPublisher eventPublisher,
                                          final ObjectMapper objectMapper,
                                          final Clock clock,
                                          final int maxRetries) {
        this.vaultPort = Objects.requireNonNull(vaultPort, "vault provisioning port must not be null");
        this.mintRepository = Objects.requireNonNull(mintRepository, "mint repository must not be null");
        this.configurationSetRepository = Objects.requireNonNull(configurationSetRepository,
            "configuration set repository must not be null");
        this.operationalControlRepository = Objects.requireNonNull(operationalControlRepository,
            "operational control repository must not be null");
        this.eventPublisher = Objects.requireNonNull(eventPublisher, "event publisher must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "object mapper must not be null");
        this.clock = clock == null ? Clock.systemUTC() : clock;
        if (maxRetries < 1) {
            throw new IllegalArgumentException("max retries must be at least 1");
        }
        this.maxRetries = maxRetries;
    }

    @Override
    public void handle(final OutboxMessage message) {
        Objects.requireNonNull(message, "outbox message must not be null");
        final String eventType = message.eventType();

        if ("CREATED".equals(eventType)) {
            handleCreated(message);
        } else if ("RETIRED".equals(eventType)) {
            handleRetired(message);
        } else if (KEYS_ROTATED_EVENT.equals(eventType)) {
            handleKeysRotated(message);
        }
    }

    private void handleCreated(final OutboxMessage message) {
        final MintId mintId = parseMintId(message);
        final UUID mintUuid = UUID.fromString(mintId.asString());

        // A CREATED message only has work to do while the mint is PROVISIONING. In every other
        // state the saga is already over (PROVISIONED, ACTIVE, SUSPENDED), an operator owns the
        // next step (PROVISION_FAILED -> PROVISIONING is an operator retry with sign-off), or the
        // mint is gone for good (DECOMMISSIONED, terminal). Provisioning anyway re-put every key
        // of the mint into Vault and then threw on the state transition, so the dispatcher
        // rescheduled the message forever: staging retried two decommissioned mints every ~16 min
        // for weeks, rewriting 22 archived keys each time (imani-deploy#135 rollback). Completing
        // the message is the only outcome that stops that.
        final Optional<MintAggregate> current = mintRepository.findById(mintId);
        if (current.isEmpty()) {
            log.warn("Vault provisioning skipped for mint {}: no such mint; completing the message",
                mintId.asString());
            return;
        }
        final LifecycleState.State state = current.get().lifecycleState().value();
        if (state != LifecycleState.State.PROVISIONING) {
            log.info("Vault provisioning skipped for mint {}: it is {} rather than PROVISIONING; "
                + "completing the message", mintId.asString(), state);
            return;
        }

        final String unit = resolveUnit(mintId);
        final List<Integer> denominations = resolveDenominations(mintId);

        try {
            vaultPort.provision(mintUuid, unit, denominations, resolveInputFeePpk(mintId));
            transitionToProvisioned(mintId, message);
        } catch (final Exception e) {
            final int attempts = message.deliveryAttempts() + 1;
            if (attempts >= maxRetries) {
                log.error("Vault provisioning permanently failed for mint {} after {} attempts",
                    mintId.asString(), attempts, e);
                compensateAndFail(mintId, mintUuid, message);
            } else {
                log.warn("Vault provisioning failed for mint {} (attempt {}/{}): {}",
                    mintId.asString(), attempts, maxRetries, e.getMessage());
                throw new OutboxMessageHandlingException(
                    "Vault provisioning failed for mint " + mintId.asString(), e);
            }
        }
    }

    private void handleKeysRotated(final OutboxMessage message) {
        final MintId mintId = parseMintId(message);
        final UUID mintUuid = UUID.fromString(mintId.asString());
        final String controlId = message.attributes().get(CONTROL_ID_ATTRIBUTE);
        if (controlId == null || controlId.isBlank()) {
            throw new OutboxMessageHandlingException(
                "Key rotation message is missing " + CONTROL_ID_ATTRIBUTE + ": " + message.eventId());
        }

        final String unit = resolveUnit(mintId);
        final List<Integer> denominations;
        try {
            denominations = resolveDenominations(mintId);
        } catch (final InvalidDenominationsConfigurationException e) {
            // Retrying cannot help until the operator corrects the list, so the rotation is
            // recorded as failed and the message completed; the operator rotates again after the PUT.
            recordRotationOutcome(controlId, "KEY_ROTATION_FAILED", e.getMessage());
            return;
        }
        // Read fresh, because a rotation is how a fee changes (ADR-0009): the operator
        // updates the configured fee and rotates, and the replacement keyset carries the
        // new one while the keyset it supersedes goes on redeeming at the old.
        final int inputFeePpk = resolveInputFeePpk(mintId);

        try {
            // Keyed on the control id, so a redelivered message derives the same
            // keyset instead of minting a second one.
            final VaultProvisioningPort.RotationResult result =
                vaultPort.rotate(mintUuid, unit, denominations, controlId, inputFeePpk);
            recordRotationOutcome(controlId, "KEY_ROTATION_COMPLETED",
                "Keyset " + result.newKeySetId() + " at " + inputFeePpk + " ppk replaces "
                    + result.previousKeySetIds());
            log.info("Key rotation completed for mint {}: {} at {} ppk replaces {}",
                mintId.asString(), result.newKeySetId(), inputFeePpk, result.previousKeySetIds());
        } catch (final Exception e) {
            final int attempts = message.deliveryAttempts() + 1;
            if (attempts >= maxRetries) {
                log.error("Key rotation permanently failed for mint {} after {} attempts",
                    mintId.asString(), attempts, e);
                recordRotationOutcome(controlId, "KEY_ROTATION_FAILED", e.getMessage());
                return;
            }
            log.warn("Key rotation failed for mint {} (attempt {}/{}): {}",
                mintId.asString(), attempts, maxRetries, e.getMessage());
            throw new OutboxMessageHandlingException(
                "Key rotation failed for mint " + mintId.asString(), e);
        }
    }

    private void recordRotationOutcome(final String controlId, final String status, final String outcome) {
        operationalControlRepository.findById(controlId).ifPresent(control ->
            operationalControlRepository.update(new OperationalControlRepository.OperationalControlRecord(
                control.controlId(),
                control.mintId(),
                control.operatorId(),
                control.controlType(),
                status,
                control.scheduledAt(),
                control.reason(),
                control.durationMinutes(),
                outcome)));
    }

    private void handleRetired(final OutboxMessage message) {
        final MintId mintId = parseMintId(message);
        try {
            vaultPort.archive(UUID.fromString(mintId.asString()));
        } catch (final Exception e) {
            log.warn("Vault archive failed for mint {}: {}", mintId.asString(), e.getMessage());
            throw new OutboxMessageHandlingException(
                "Vault archive failed for mint " + mintId.asString(), e);
        }
    }

    private void transitionToProvisioned(final MintId mintId, final OutboxMessage message) {
        final MintAggregate aggregate = mintRepository.findById(mintId)
            .orElseThrow(() -> new OutboxMessageHandlingException(
                "Mint not found during provisioning: " + mintId.asString()));
        if (aggregate.lifecycleState().value() != LifecycleState.State.PROVISIONING) {
            // Moved on (typically decommissioned) while the vault call was in flight. The keys
            // are written either way; there is no transition left for this saga to make.
            log.info("Mint {} became {} during provisioning; not marking it PROVISIONED",
                mintId.asString(), aggregate.lifecycleState().value());
            return;
        }
        final AuditMetadata audit = new AuditMetadata("system", "Vault provisioned", clock.instant());
        final MintAggregate provisioned = aggregate.markProvisioned(audit);
        mintRepository.save(provisioned);

        final String versionTag = extractVersionTag(message);
        eventPublisher.publish(MintLifecycleEvent.vaultProvisioned(
            mintId,
            aggregate.lifecycleState().value(),
            provisioned.lifecycleState().value(),
            provisioned.configurationSet().revisionId(),
            versionTag,
            provisioned.auditMetadata()));
    }

    private void compensateAndFail(final MintId mintId, final UUID mintUuid, final OutboxMessage message) {
        try {
            vaultPort.compensate(mintUuid);
        } catch (final Exception ex) {
            log.warn("Vault compensation also failed for mint {}: {}", mintId.asString(), ex.getMessage());
        }

        final MintAggregate aggregate = mintRepository.findById(mintId).orElse(null);
        if (aggregate != null && aggregate.lifecycleState().value() != LifecycleState.State.PROVISIONING) {
            // PROVISION_FAILED is only reachable from PROVISIONING. Attempting it from a terminal
            // DECOMMISSIONED threw "State is terminal", and the message was retried forever.
            log.warn("Mint {} became {} during provisioning; not marking it PROVISION_FAILED",
                mintId.asString(), aggregate.lifecycleState().value());
            return;
        }
        if (aggregate != null) {
            final AuditMetadata audit = new AuditMetadata("system", "Vault provisioning failed", clock.instant());
            final MintAggregate failed = aggregate.markProvisionFailed(audit);
            mintRepository.save(failed);

            final String versionTag = extractVersionTag(message);
            eventPublisher.publish(MintLifecycleEvent.vaultProvisionFailed(
                mintId,
                aggregate.lifecycleState().value(),
                failed.lifecycleState().value(),
                failed.configurationSet().revisionId(),
                versionTag,
                failed.auditMetadata()));
        }
    }

    private MintId parseMintId(final OutboxMessage message) {
        try {
            final JsonNode node = objectMapper.readTree(message.payload());
            final JsonNode mintIdNode = node.get("mintId");
            if (mintIdNode == null || mintIdNode.isNull()) {
                // Typed rather than an NPE: the dispatcher records a failure against
                // this message and carries on, where an unchecked exception aborts
                // the whole cycle and stalls every other message behind it.
                throw new OutboxMessageHandlingException(
                    "Outbox payload carries no mintId: " + message.eventId());
            }
            return MintId.fromString(mintIdNode.asText());
        } catch (final JsonProcessingException e) {
            throw new OutboxMessageHandlingException("Failed to parse mint id from outbox payload", e);
        }
    }

    private String extractVersionTag(final OutboxMessage message) {
        try {
            final JsonNode node = objectMapper.readTree(message.payload());
            final JsonNode tag = node.get("versionTag");
            return tag != null ? tag.asText("v1") : "v1";
        } catch (final JsonProcessingException e) {
            return "v1";
        }
    }

    private String resolveUnit(final MintId mintId) {
        final List<ConfigurationSet> configs = configurationSetRepository.findByMintId(mintId);
        if (!configs.isEmpty()) {
            final ConfigurationSet latest = configs.getLast();
            final String unit = latest.parameters().get(CONFIG_UNIT);
            if (unit != null && !unit.isBlank()) {
                return unit;
            }
        }
        return DEFAULT_UNIT;
    }

    private List<Integer> resolveDenominations(final MintId mintId) {
        final List<ConfigurationSet> configs = configurationSetRepository.findByMintId(mintId);
        if (!configs.isEmpty()) {
            final ConfigurationSet latest = configs.getLast();
            final String denomStr = latest.parameters().get(CONFIG_DENOMINATIONS);
            if (denomStr != null && !denomStr.isBlank()) {
                return parseStoredDenominations(mintId, denomStr);
            }
        }
        return DEFAULT_DENOMINATIONS;
    }

    /**
     * Legacy mints may store a list that is not powers of two. Their existing keysets keep serving,
     * since the protocol mint never reads this value; only deriving a new keyset is refused.
     */
    private static List<Integer> parseStoredDenominations(final MintId mintId, final String stored) {
        try {
            return Denominations.parse(stored).amounts();
        } catch (final IllegalArgumentException e) {
            final InvalidDenominationsConfigurationException coded =
                new InvalidDenominationsConfigurationException(mintId, e);
            log.error(coded.getMessage());
            throw coded;
        }
    }

    /**
     * The NUT-02 fee the mint's keyset charges, in parts per thousand inputs.
     *
     * <p>An unreadable or negative value falls back to charging nothing rather than
     * failing provisioning: a mint that cannot be provisioned serves nobody, whereas one
     * provisioned free of charge is exactly the mint an operator had before configuring a
     * fee. The bad value is logged so the operator can see the fee did not take effect.
     */
    private int resolveInputFeePpk(final MintId mintId) {
        final List<ConfigurationSet> configs = configurationSetRepository.findByMintId(mintId);
        if (configs.isEmpty()) {
            return DEFAULT_INPUT_FEE_PPK;
        }
        final String configured = configs.getLast().parameters().get(CONFIG_INPUT_FEE_PPK);
        if (configured == null || configured.isBlank()) {
            return DEFAULT_INPUT_FEE_PPK;
        }
        try {
            final int fee = Integer.parseInt(configured.trim());
            if (fee < 0) {
                log.warn("Ignoring negative {} of {} for mint {}; provisioning free of charge",
                    CONFIG_INPUT_FEE_PPK, fee, mintId.asString());
                return DEFAULT_INPUT_FEE_PPK;
            }
            return fee;
        } catch (final NumberFormatException e) {
            log.warn("Ignoring unreadable {} of '{}' for mint {}; provisioning free of charge",
                CONFIG_INPUT_FEE_PPK, configured, mintId.asString());
            return DEFAULT_INPUT_FEE_PPK;
        }
    }
}
