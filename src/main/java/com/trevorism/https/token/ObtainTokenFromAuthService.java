package com.trevorism.https.token;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.trevorism.http.HttpClient;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

public abstract class ObtainTokenFromAuthService implements ObtainTokenStrategy {

    private static final String TOKEN_ENDPOINT = "https://auth.trevorism.com/token";
    private static final Duration REFRESH_AHEAD_OF_EXPIRY = Duration.ofMinutes(1);
    private static final Duration LIFETIME_WHEN_EXPIRY_UNREADABLE = Duration.ofMinutes(10);
    private static final Map<String, TokenSlot> SLOTS_BY_CLIENT_ID = new ConcurrentHashMap<>();

    private final Gson gson = new Gson();
    private HttpClient httpClient;

    public String getToken() {
        String clientId = getClientId();
        String clientSecret = getClientSecret();
        if (clientId == null || clientSecret == null) {
            throw new InvalidTokenCredentialsException();
        }
        TokenSlot slot = SLOTS_BY_CLIENT_ID.computeIfAbsent(clientId, id -> new TokenSlot());
        IssuedToken issued = slot.current;
        if (issued != null && issued.isUsable()) {
            return issued.value();
        }
        return awaitRefresh(slot, clientId, clientSecret).value();
    }

    private IssuedToken awaitRefresh(TokenSlot slot, String clientId, String clientSecret) {
        CompletableFuture<IssuedToken> refresh;
        boolean leader;
        synchronized (slot) {
            IssuedToken issued = slot.current;
            if (issued != null && issued.isUsable()) {
                return issued;
            }
            leader = slot.refresh == null;
            if (leader) {
                slot.refresh = new CompletableFuture<>();
            }
            refresh = slot.refresh;
        }
        if (leader) {
            try {
                IssuedToken issued = issue(fetchToken(clientId, clientSecret));
                slot.current = issued;
                refresh.complete(issued);
            } catch (Throwable failure) {
                refresh.completeExceptionally(failure);
            } finally {
                synchronized (slot) {
                    slot.refresh = null;
                }
            }
        }
        try {
            return refresh.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw e;
        }
    }

    @Override
    public void setHttpClient(HttpClient client) {
        this.httpClient = client;
    }

    private String fetchToken(String clientId, String clientSecret) {
        String json = gson.toJson(new TokenRequest(clientId, clientSecret));
        String token;
        try {
            token = httpClient.post(TOKEN_ENDPOINT, json);
        } catch (Exception e) {
            throw new InvalidTokenCredentialsException(e);
        }
        if (token == null || token.isBlank()) {
            throw new InvalidTokenCredentialsException();
        }
        return token;
    }

    private IssuedToken issue(String token) {
        Instant refreshAt = readExpiry(token)
                .map(expiry -> expiry.minus(REFRESH_AHEAD_OF_EXPIRY))
                .orElseGet(() -> Instant.now().plus(LIFETIME_WHEN_EXPIRY_UNREADABLE));
        return new IssuedToken(token, refreshAt);
    }

    private Optional<Instant> readExpiry(String token) {
        try {
            String payload = new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);
            return Optional.of(Instant.ofEpochSecond(gson.fromJson(payload, JsonObject.class).get("exp").getAsLong()));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    protected abstract String getClientId();
    protected abstract String getClientSecret();

    private static final class TokenSlot {
        private volatile IssuedToken current;
        private CompletableFuture<IssuedToken> refresh;
    }

    private record IssuedToken(String value, Instant refreshAt) {
        boolean isUsable() {
            return Instant.now().isBefore(refreshAt);
        }
    }
}
