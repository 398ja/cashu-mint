package xyz.tcheeric.cashu.mint.rest.config;

import java.util.Arrays;
import java.util.List;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * Spec 002 T311 — locks {@code /admin/**} behind HTTP Basic auth. All public
 * NUT endpoints ({@code /v1/**}), webhook delivery, WebSocket upgrade and
 * static error pages stay open.
 *
 * <p>This chain guards the public API port only. Actuator is served from a separate
 * management port (issue #346) and is claimed by {@link ManagementSecurityConfig}'s
 * higher-precedence chain, so no rule in this class can expose it.
 *
 * <p>The admin password comes from {@code cashu.mint.admin.password}. When
 * unset/blank, NO admin user is registered: every {@code /admin/**}
 * request returns 401 Unauthorized and a WARN log fires at boot. Set
 * {@code MINT_ADMIN_PASSWORD} (or the equivalent property) to enable
 * operator access.
 *
 * <p>Operators may supply a password with an explicit Spring Security
 * encoder prefix (e.g. {@code {bcrypt}$2a$10$...}); when present, the
 * prefix is preserved verbatim so the {@code DelegatingPasswordEncoder}
 * routes through the named encoder. Plain-text values are wrapped with
 * {@code {noop}} automatically.
 *
 * <p>"Service-account auth" in the spec sense means a deterministic
 * principal (username/password tuple) that operator tooling can rotate
 * out-of-band. A future iteration could swap this in-memory provider for
 * a JWT verifier or an OIDC service-account integration; the
 * {@code SecurityFilterChain} contract above stays the same.
 */
@Slf4j
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    @Order(2)
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .cors(Customizer.withDefaults())
                .csrf(csrf -> csrf.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(authz -> authz
                        // imani-support-agent ADR 0018: the reconciliation read. Its own identity
                        // reads this and nothing else; an operator may read it too. Before the
                        // broader /admin/** rule, which would otherwise shadow it.
                        .requestMatchers(HttpMethod.GET, "/admin/reconciliation/**")
                        .hasAnyRole(RECONCILIATION_READER_ROLE, "ADMIN")
                        // ADR 0019: write off or reinstate one voucher quote. The writer identity
                        // reaches these two paths, by POST, and nothing else; the reader cannot.
                        .requestMatchers(HttpMethod.POST, "/admin/reconciliation/vouchers/*/write-off",
                                "/admin/reconciliation/vouchers/*/reinstate")
                        .hasAnyRole(RECONCILIATION_WRITER_ROLE, "ADMIN")
                        // Spec 002 T311: /admin/** requires the admin role.
                        .requestMatchers("/admin/**").hasRole("ADMIN")
                        // Spec 035: the voucher provenance lookup is a public
                        // read-only endpoint. Surfaces face_value,
                        // original_token_amount, issuance_ratio so a receiving
                        // wallet can correct partial-spend display. No
                        // identity-bearing fields in the response (the
                        // voucher_id is the lookup key already known to the
                        // caller). MUST be evaluated BEFORE the broader
                        // /v1/vouchers/** ADMIN rule below.
                        .requestMatchers(HttpMethod.GET, "/v1/vouchers/*/provenance").permitAll()
                        // The issuance record of a voucher quote (its bound voucher id and the
                        // hash of the outputs signed under it) is read by the gateway that audits
                        // voucher issuances. Its service identity holds ISSUANCE_READER and can
                        // read this and nothing else; an operator may read it too. Before the
                        // broader ADMIN rule below, which would otherwise shadow it.
                        .requestMatchers(HttpMethod.GET, "/v1/vouchers/quotes/*/issuance")
                        .hasAnyRole(ISSUANCE_READER_ROLE, "ADMIN")
                        // Spec 003 FR-007: every other voucher endpoint
                        // requires an authenticated principal. Today we accept
                        // the admin role; a follow-up adds merchant principals
                        // (JWT or service-account) without changing the contract.
                        .requestMatchers("/v1/vouchers/**").hasRole("ADMIN")
                        // OPTIONS preflight is always allowed.
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        // All other paths (NUT endpoints, /webhook/**, WebSocket
                        // upgrades, static) stay open — the mint's public contract is
                        // unchanged. Actuator is NOT in this list: it moved to its own
                        // management port (issue #346) and is matched by
                        // ManagementSecurityConfig's @Order(1) chain before this one runs.
                        .anyRequest().permitAll())
                .httpBasic(httpBasic -> {});
        return http.build();
    }

    @Bean
    public UserDetailsService adminUserDetails(
            @Value("${cashu.mint.admin.username:admin}") String username,
            @Value("${cashu.mint.admin.password:}") String password,
            @Value("${cashu.mint.issuance-reader.username:issuance-reader}") String readerUsername,
            @Value("${cashu.mint.issuance-reader.password:}") String readerPassword,
            @Value("${cashu.mint.reconciliation.username:reconciliation}") String reconUsername,
            @Value("${cashu.mint.reconciliation.password:}") String reconPassword,
            @Value("${cashu.mint.reconciliation.writer-username:reconciliation-writer}") String writerUsername,
            @Value("${cashu.mint.reconciliation.writer-password:}") String writerPassword) {
        InMemoryUserDetailsManager users = adminUsers(username, password);
        UserDetails reader = issuanceReader(readerUsername, readerPassword, username);
        if (reader != null) {
            users.createUser(reader);
        }
        UserDetails recon = reconciliationReader(reconUsername, reconPassword, username, readerUsername);
        if (recon != null) {
            users.createUser(recon);
        }
        UserDetails writer = reconciliationWriter(writerUsername, writerPassword,
                new java.util.HashSet<>(java.util.Arrays.asList(username, readerUsername, reconUsername)));
        if (writer != null) {
            users.createUser(writer);
        }
        return users;
    }

    /** Role of the support console's write-off identity (ADR 0019): two POST paths, nothing else. */
    static final String RECONCILIATION_WRITER_ROLE = "RECONCILIATION_WRITER";

    /** The write-off identity, or null when no password is set. Never shares another user's name. */
    static UserDetails reconciliationWriter(String username, String password, java.util.Set<String> taken) {
        if (password == null || password.isBlank()) {
            return null;
        }
        if (username == null || username.isBlank() || taken.contains(username)) {
            throw new IllegalStateException("cashu.mint.reconciliation.writer-username must be set and differ "
                    + "from the admin, issuance-reader and reconciliation usernames");
        }
        String stored = password.startsWith("{") ? password : "{noop}" + password;
        log.info("Reconciliation writer auth wired: username='{}'", username);
        return User.withUsername(username).password(stored).roles(RECONCILIATION_WRITER_ROLE).build();
    }

    /** Role of the support console's identity: reads /admin/reconciliation/**, nothing else. */
    static final String RECONCILIATION_READER_ROLE = "RECONCILIATION_READER";

    /** The reconciliation identity, or null when no password is set. Never shares another user's name. */
    static UserDetails reconciliationReader(String username, String password, String adminUsername,
                                            String issuanceReaderUsername) {
        if (password == null || password.isBlank()) {
            return null;
        }
        if (username == null || username.isBlank() || username.equals(adminUsername)
                || username.equals(issuanceReaderUsername)) {
            throw new IllegalStateException("cashu.mint.reconciliation.username must be set and differ "
                    + "from the admin and issuance-reader usernames");
        }
        String stored = password.startsWith("{") ? password : "{noop}" + password;
        log.info("Reconciliation reader auth wired: username='{}'", username);
        return User.withUsername(username).password(stored).roles(RECONCILIATION_READER_ROLE).build();
    }

    /** Role of the gateway's service identity: reads voucher issuance records, nothing else. */
    static final String ISSUANCE_READER_ROLE = "ISSUANCE_READER";

    /**
     * The gateway's issuance-reader identity, or null when no password is set, which leaves the
     * issuance record readable by operators only. Never shares the admin's username, so one
     * credential cannot shadow the other.
     */
    static UserDetails issuanceReader(String username, String password, String adminUsername) {
        if (password == null || password.isBlank()) {
            return null;
        }
        if (username == null || username.isBlank() || username.equals(adminUsername)) {
            throw new IllegalStateException("cashu.mint.issuance-reader.username must be set and differ "
                    + "from the admin username");
        }
        String stored = password.startsWith("{") ? password : "{noop}" + password;
        log.info("Issuance reader auth wired: username='{}'", username);
        return User.withUsername(username).password(stored).roles(ISSUANCE_READER_ROLE).build();
    }

    private static InMemoryUserDetailsManager adminUsers(String username, String password) {
        // When the admin password is unset/blank we register ZERO users.
        // The SecurityFilterChain still requires hasRole("ADMIN") on
        // /admin/**, so requests return 401 Unauthorized — there is no
        // guessable fallback credential. Prior versions of this code
        // mounted a sentinel password string ("__admin_password_unset...")
        // which, while non-random, was still source-visible and therefore
        // a publicly-guessable credential. Reverted to fail-closed.
        if (password == null || password.isBlank()) {
            log.warn("Admin auth NOT wired — cashu.mint.admin.password is unset. "
                    + "/admin/** endpoints will reject every request with 401. "
                    + "Set MINT_ADMIN_PASSWORD to enable operator access.");
            return new InMemoryUserDetailsManager();
        }
        // Honour an explicit encoder prefix when the operator supplies one
        // (e.g. {bcrypt}$2a$10$...). Only prefix with {noop} when the
        // value is plain text — otherwise the {bcrypt}/{argon2}/etc.
        // hash would be compared literally and admin auth would silently
        // never accept the correct password.
        // {noop} means the configured value is compared as plain text. That is a real weakness
        // if the property leaks (audit M-1), so operators are pointed at the alternative rather
        // than left to discover it: DelegatingPasswordEncoder honours an explicit {bcrypt}
        // prefix, and the branch below preserves it.
        if (!password.startsWith("{")) {
            // Reachable only under the local profile: AdminPasswordStrengthValidator refuses an
            // unprefixed value at startup in every other profile (issue #426), because a warning
            // is not a decision and nothing here stopped one reaching production.
            log.warn("Admin password is stored in plain text. Prefer a hashed value: generate one "
                    + "with `spring encodepassword <password>` and set it including the {bcrypt} "
                    + "prefix.");
        }
        String stored = password.startsWith("{") ? password : "{noop}" + password;
        UserDetails admin = User.withUsername(username)
                .password(stored)
                .roles("ADMIN")
                .build();
        log.info("Admin auth wired: username='{}' encoder={}", username,
                password.startsWith("{") ? password.substring(0, password.indexOf('}') + 1) : "{noop}");
        return new InMemoryUserDetailsManager(admin);
    }

    // No explicit PasswordEncoder bean — Spring Security's default
    // DelegatingPasswordEncoder strips the {noop} prefix on the stored
    // password and compares plain text. Operators who want bcrypt can
    // configure cashu.mint.admin.password to start with {bcrypt}<hash>.

    /**
     * Spec 041 (T001 / SA-004) — CORS configuration for the public NUT
     * surface. The customer wallet (imani-apps) reads the mint URL from
     * {@code GET /api/v1/config} and then calls NUT-04 / NUT-07 / NUT-12
     * endpoints directly from the browser. Those calls require
     * {@code Access-Control-Allow-Origin} on every endpoint the wallet
     * touches: {@code /v1/info}, {@code /v1/keysets}, {@code /v1/keys/&#42;},
     * {@code /v1/mint/quote/&#42;}, {@code /v1/mint/&#42;},
     * {@code /v1/melt/quote/&#42;}, {@code /v1/melt/&#42;}, {@code /v1/swap},
     * {@code /v1/checkstate}, {@code /v1/restore}.
     *
     * <p>Allowed origins are sourced from
     * {@code cashu.mint.cors.allowed-origins} (relaxed-binding env var
     * {@code CASHU_MINT_CORS_ALLOWED_ORIGINS}) — comma-separated list. When
     * unset the bean falls back to the conservative wildcard list
     * {@code [*]} which matches Spring's default permissive behaviour for
     * a public NUT endpoint; operators are expected to set the env var to
     * their specific wallet origin(s) on production deployments.
     *
     * <p>Allowed methods cover the actual NUT methods used by the wallet
     * (GET, POST, OPTIONS). Allowed headers are {@code *} because cashu
     * requests carry only {@code content-type: application/json} today and
     * no auth headers on public NUT endpoints. Preflight cached for an
     * hour to amortise the overhead.
     */
    @Bean
    public CorsConfigurationSource corsConfigurationSource(
            @Value("${cashu.mint.cors.allowed-origins:}") String allowedOriginsCsv,
            Environment environment) {
        CorsConfiguration config = new CorsConfiguration();
        List<String> origins = Arrays.stream(allowedOriginsCsv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        if (origins.isEmpty()) {
            // Unset. `*` is defensible for a genuinely public NUT surface — browsers reject it
            // on credentialed requests, and these endpoints carry no credentials — but a
            // deployment should not arrive at it by default (AppSec finding I-1, issue #430).
            // The previous code defaulted the property to `*` and logged a warning, which made
            // "nobody configured this" indistinguishable from "we chose `*`".
            //
            // Outside the local profile that is now a startup failure. Writing `*` explicitly
            // still works and is the documented way to keep the wildcard: the point is to
            // convert a default into a decision, not to remove the option.
            if (!isLocalProfile(environment)) {
                throw new IllegalStateException(
                        "cashu.mint.cors.allowed-origins is unset. The mint will not guess a "
                                + "CORS policy for a non-local deployment. Set it to the wallet "
                                + "origin(s) you serve, or to `*` if you intend the NUT surface "
                                + "to be readable from any origin (which is reasonable for a "
                                + "public mint, but should be a decision rather than a default).");
            }
            log.warn("CORS is allowing ANY origin because cashu.mint.cors.allowed-origins is "
                    + "unset. Permitted under the local profile only; a non-local profile fails "
                    + "startup instead.");
            config.addAllowedOriginPattern("*");
        } else if (origins.contains("*")) {
            log.info("CORS is allowing any origin by explicit configuration.");
            config.addAllowedOriginPattern("*");
        } else {
            config.setAllowedOrigins(origins);
        }
        config.setAllowedMethods(List.of("GET", "POST", "OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        config.setMaxAge(3600L);
        log.info("CORS configured for cashu NUT surface: allowed_origins={}",
                origins.isEmpty() ? "[*]" : origins);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        // Apply to all public NUT endpoints. /admin/** is still protected
        // by the SecurityFilterChain's hasRole("ADMIN") rule; if an
        // operator wants admin CORS they should configure a separate
        // restrictive policy.
        source.registerCorsConfiguration("/v1/**", config);
        source.registerCorsConfiguration("/webhook/**", config);
        return source;
    }

    /**
     * Whether the mint is running under the {@code local} development profile.
     *
     * <p>Matches how {@code WebhookSecretStartupValidator} and
     * {@code AdminPasswordStrengthValidator} decide the same question: {@code local} is for
     * iterating without configuring production concerns, every other profile is treated as a
     * real deployment.
     */
    private static boolean isLocalProfile(Environment environment) {
        for (String profile : environment.getActiveProfiles()) {
            if ("local".equalsIgnoreCase(profile)) {
                return true;
            }
        }
        return false;
    }
}
