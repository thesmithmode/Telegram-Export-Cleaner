package com.tcleaner.dashboard.web;

import com.tcleaner.ai.AiProviders;
import com.tcleaner.ai.AiValidationAdmission;
import com.tcleaner.ai.AiVault;
import com.tcleaner.dashboard.auth.telegram.MiniAppSettingsAuth;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Private, bearer-scoped Mini App API for personal AI credentials. */
@RestController
@RequestMapping("/dashboard/mini-app/api/ai")
public class MiniAppAiSettingsController {
    private final MiniAppSettingsAuth auth;
    private final AiVault vault;
    private final AiProviders providers;
    private final AiValidationAdmission admission;
    private final Cache<String, List<AiProviders.Model>> modelCatalogs = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(2)).maximumSize(128).build();

    public MiniAppAiSettingsController(MiniAppSettingsAuth auth, AiVault vault, AiProviders providers,
                                       AiValidationAdmission admission) {
        this.auth = auth;
        this.vault = vault;
        this.providers = providers;
        this.admission = admission;
    }

    public record ExchangeRequest(String initData) { }
    public record ExchangeResponse(String token, long expiresInSeconds) { }
    public record KeyRequest(String provider, String key, String revision) {
        public KeyRequest(String provider, String key) {
            this(provider, key, null);
        }
    }
    public record SaveRequest(String provider, String key, String modelId, String revision) {
        public SaveRequest(String provider, String key, String modelId) {
            this(provider, key, modelId, null);
        }
    }
    public record DeleteRequest(String provider, String revision) { }
    public record ProviderView(String id, String label) { }
    public record ModelView(String id, String inputUsdPerMillion, String outputUsdPerMillion,
                            boolean free, boolean priceKnown) { }
    public record SettingsView(List<AiVault.Credential> credentials, String activeProvider, String activeModel) { }

    @PostMapping("/session")
    public ExchangeResponse exchange(@RequestBody ExchangeRequest request) {
        if (request == null) {
            throw new InvalidRequest();
        }
        return new ExchangeResponse(auth.exchange(request.initData()), 300);
    }

    @GetMapping("/providers")
    public List<ProviderView> providers(@RequestHeader(value = "X-Mini-App-Session", required = false) String token) {
        owner(token);
        requireAiEnabled();
        return providers.adapters().stream().filter(adapter -> AiProviders.supportsRecap(adapter.id()))
                .map(adapter -> new ProviderView(adapter.id(), adapter.label())).toList();
    }

    @GetMapping("/settings")
    public SettingsView settings(@RequestHeader(value = "X-Mini-App-Session", required = false) String token) {
        long owner = owner(token);
        requireAiEnabled();
        var active = vault.activeProfile(owner);
        return new SettingsView(vault.credentials(owner),
                active.map(profile -> profile.credential().provider()).orElse(null),
                active.map(AiVault.Profile::modelId).orElse(null));
    }

    @PostMapping("/models")
    public List<ModelView> models(@RequestHeader(value = "X-Mini-App-Session", required = false) String token,
                                  @RequestBody KeyRequest request) {
        long owner = owner(token);
        requireAiEnabled();
        if (request == null) {
            throw new InvalidRequest();
        }
        var adapter = supportedAdapter(request.provider());
        byte[] key = connectionKey(owner, adapter.id(), request.key(), request.revision());
        try {
            String catalogKey = catalogKey(token, adapter.id(), request.revision(), key);
            var decision = admission.acquire(owner, adapter.id());
            if (!decision.admitted()) {
                throw admissionDenied(decision.status());
            }
            try (var lease = decision.lease()) {
                List<AiProviders.Model> models = List.copyOf(adapter.listTextModels(key));
                modelCatalogs.put(catalogKey, models);
                return models.stream().map(MiniAppAiSettingsController::modelView).toList();
            }
        } finally {
            java.util.Arrays.fill(key, (byte) 0);
        }
    }

    @PostMapping("/save")
    public ResponseEntity<Map<String, String>> probeAndSave(
            @RequestHeader(value = "X-Mini-App-Session", required = false) String token,
            @RequestBody SaveRequest request) {
        long owner = owner(token);
        requireAiEnabled();
        if (request == null || request.modelId() == null || request.modelId().length() > 200) {
            throw new InvalidRequest();
        }
        var adapter = supportedAdapter(request.provider());
        byte[] key = connectionKey(owner, adapter.id(), request.key(), request.revision());
        try {
            String catalogKey = catalogKey(token, adapter.id(), request.revision(), key);
            List<AiProviders.Model> catalog = modelCatalogs.getIfPresent(catalogKey);
            if (catalog == null) {
                throw new ExpiredCatalog();
            }
            var decision = admission.acquire(owner, adapter.id());
            if (!decision.admitted()) {
                throw admissionDenied(decision.status());
            }
            try (var lease = decision.lease()) {
                AiProviders.Model selected = catalog.stream()
                        .filter(model -> model.id().equals(request.modelId())).findFirst()
                        .orElseThrow(() -> new InvalidModel());
                adapter.probeRecap(key, selected);
                // The old credential and active profile are replaced only after the selected model answers.
                if (request.revision() == null) {
                    vault.saveProfile(owner, adapter.id(), key, selected);
                } else if (!vault.updateProfile(owner, adapter.id(), request.revision(), key, selected)) {
                    throw new CredentialChanged();
                }
                modelCatalogs.invalidate(catalogKey);
            }
            return ResponseEntity.ok(Map.of("status", "saved"));
        } finally {
            java.util.Arrays.fill(key, (byte) 0);
        }
    }

    @DeleteMapping("/credential")
    public ResponseEntity<Void> delete(@RequestHeader(value = "X-Mini-App-Session", required = false) String token,
                                       @RequestBody DeleteRequest request) {
        long owner = owner(token);
        if (request == null || !validProvider(request.provider()) || !validRevision(request.revision())) {
            throw new InvalidRequest();
        }
        return vault.delete(owner, request.provider(), request.revision())
                ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }

    @ExceptionHandler(MiniAppSettingsAuth.Unauthorized.class)
    ResponseEntity<Map<String, String>> unauthorized() {
        return error(HttpStatus.UNAUTHORIZED, "auth");
    }

    @ExceptionHandler({AiVault.Unavailable.class, MiniAppSettingsAuth.Unavailable.class})
    ResponseEntity<Map<String, String>> unavailable() {
        return error(HttpStatus.SERVICE_UNAVAILABLE, "unavailable");
    }

    @ExceptionHandler(Busy.class)
    ResponseEntity<Map<String, String>> busy(Busy busy) {
        return error(HttpStatus.TOO_MANY_REQUESTS, busy.code);
    }

    @ExceptionHandler(AiProviders.Failure.class)
    ResponseEntity<Map<String, String>> providerFailure(AiProviders.Failure failure) {
        HttpStatus status = switch (failure.error()) {
            case AUTH -> HttpStatus.UNAUTHORIZED;
            case POLICY -> HttpStatus.FORBIDDEN;
            case QUOTA -> HttpStatus.TOO_MANY_REQUESTS;
            case MODEL, CONTEXT -> HttpStatus.BAD_REQUEST;
            case NETWORK -> HttpStatus.SERVICE_UNAVAILABLE;
            case RESPONSE -> HttpStatus.BAD_GATEWAY;
        };
        Map<String, String> body = new HashMap<>();
        body.put("error", failure.error().name().toLowerCase(java.util.Locale.ROOT));
        if (failure.providerStatus() != null) {
            body.put("providerStatus", failure.providerStatus().toString());
        }
        if (failure.providerCode() != null && failure.providerCode().matches("[A-Za-z0-9._:-]{1,40}")) {
            body.put("providerCode", failure.providerCode());
        }
        return ResponseEntity.status(status).body(body);
    }

    @ExceptionHandler({InvalidModel.class, InvalidRequest.class})
    ResponseEntity<Map<String, String>> invalidRequest() {
        return error(HttpStatus.BAD_REQUEST, "invalid_request");
    }

    @ExceptionHandler(ExpiredCatalog.class)
    ResponseEntity<Map<String, String>> expiredCatalog() {
        return error(HttpStatus.CONFLICT, "catalog_expired");
    }

    @ExceptionHandler(CredentialChanged.class)
    ResponseEntity<Map<String, String>> credentialChanged() {
        return error(HttpStatus.CONFLICT, "credential_changed");
    }

    private long owner(String token) {
        return auth.owner(token);
    }

    private void requireAiEnabled() {
        if (!vault.enabled()) {
            throw new MiniAppSettingsAuth.Unavailable();
        }
    }

    private AiProviders.Adapter supportedAdapter(String id) {
        if (!supported(id)) {
            throw new InvalidRequest();
        }
        return providers.get(id);
    }

    private static Busy admissionDenied(AiValidationAdmission.Status status) {
        if (status == AiValidationAdmission.Status.UNAVAILABLE) {
            throw new MiniAppSettingsAuth.Unavailable();
        }
        return new Busy(status.name().toLowerCase(java.util.Locale.ROOT));
    }

    private static String catalogKey(String session, String provider, String revision, byte[] key) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(session.getBytes(StandardCharsets.US_ASCII));
            digest.update((byte) 0);
            digest.update(provider.getBytes(StandardCharsets.US_ASCII));
            digest.update((byte) 0);
            if (revision != null) {
                digest.update(revision.getBytes(StandardCharsets.US_ASCII));
                digest.update((byte) 0);
            }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest(key));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private static boolean supported(String id) {
        return validProvider(id) && AiProviders.supportsRecap(id);
    }

    private static boolean validProvider(String id) {
        return id != null && id.matches("[a-z0-9-]{1,32}");
    }

    private static boolean validRevision(String revision) {
        return revision != null && revision.matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    }

    private byte[] connectionKey(long owner, String provider, String value, String revision) {
        if (revision == null) {
            return keyBytes(provider, value);
        }
        if (!validRevision(revision) || (value != null && !value.isEmpty())) {
            throw new InvalidRequest();
        }
        return vault.openKey(owner, provider, revision).orElseThrow(CredentialChanged::new);
    }

    private static byte[] keyBytes(String provider, String value) {
        if (value == null || value.length() > 512 || !AiProviders.accepts(provider, value)
                || !StandardCharsets.US_ASCII.newEncoder().canEncode(value)) {
            throw new InvalidRequest();
        }
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    private static ModelView modelView(AiProviders.Model model) {
        boolean known = model.inputPrice() != null && model.outputPrice() != null;
        boolean free = known && model.inputPrice().signum() == 0 && model.outputPrice().signum() == 0;
        return new ModelView(model.id(), model.inputPrice() == null ? null : model.inputPrice().toPlainString(),
                model.outputPrice() == null ? null : model.outputPrice().toPlainString(), free, known);
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, String code) {
        return ResponseEntity.status(status).body(Map.of("error", code));
    }

    private static final class Busy extends RuntimeException {
        private final String code;

        private Busy(String code) {
            this.code = code;
        }
    }
    private static final class InvalidModel extends RuntimeException { }
    private static final class InvalidRequest extends RuntimeException { }
    private static final class CredentialChanged extends RuntimeException { }
    private static final class ExpiredCatalog extends RuntimeException { }
}
