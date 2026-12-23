package com.trevorism.https.token

import com.trevorism.http.HttpClient
import org.junit.jupiter.api.Test

import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

import static org.junit.jupiter.api.Assertions.assertEquals
import static org.junit.jupiter.api.Assertions.assertNotEquals
import static org.junit.jupiter.api.Assertions.assertThrows

class ObtainTokenFromAuthServiceCachingTest {

    private final AtomicInteger tokenRequests = new AtomicInteger()

    @Test
    void testConcurrentCallersShareOneTokenRequest() {
        String clientId = uniqueClientId()
        HttpClient slowAuth = authReturning { Thread.sleep(200); jwtExpiringAt(Instant.now().plusSeconds(900)) }
        CountDownLatch start = new CountDownLatch(1)

        List<String> tokens = Executors.newVirtualThreadPerTaskExecutor().withCloseable { executor ->
            List futures = (1..40).collect {
                executor.submit({ start.await(); strategyFor(clientId, slowAuth).getToken() } as Callable<String>)
            }
            start.countDown()
            futures*.get()
        }

        assertEquals(1, tokenRequests.get())
        assertEquals(1, tokens.unique().size())
    }

    @Test
    void testTokenIsReusedAcrossInstancesForSameClient() {
        String clientId = uniqueClientId()
        HttpClient auth = authReturning { jwtExpiringAt(Instant.now().plusSeconds(900)) }

        String first = strategyFor(clientId, auth).getToken()
        String second = strategyFor(clientId, auth).getToken()

        assertEquals(first, second)
        assertEquals(1, tokenRequests.get())
    }

    @Test
    void testDifferentClientsGetSeparateTokens() {
        HttpClient auth = authReturning { "header.${tokenRequests.get()}.signature".toString() }

        String first = strategyFor(uniqueClientId(), auth).getToken()
        String second = strategyFor(uniqueClientId(), auth).getToken()

        assertNotEquals(first, second)
        assertEquals(2, tokenRequests.get())
    }

    @Test
    void testTokenNearExpiryIsRefreshed() {
        String clientId = uniqueClientId()
        HttpClient auth = authReturning { jwtExpiringAt(Instant.now().plusSeconds(30)) }
        ObtainTokenFromAuthService strategy = strategyFor(clientId, auth)

        strategy.getToken()
        strategy.getToken()

        assertEquals(2, tokenRequests.get())
    }

    @Test
    void testTokenWithoutReadableExpiryIsStillCached() {
        String clientId = uniqueClientId()
        HttpClient auth = authReturning { "opaque-token" }
        ObtainTokenFromAuthService strategy = strategyFor(clientId, auth)

        assertEquals("opaque-token", strategy.getToken())
        assertEquals("opaque-token", strategy.getToken())
        assertEquals(1, tokenRequests.get())
    }

    @Test
    void testFailedTokenRequestIsNotCached() {
        String clientId = uniqueClientId()
        HttpClient flakyAuth = authReturning {
            if (tokenRequests.get() == 1) {
                throw new IllegalStateException("auth unavailable")
            }
            jwtExpiringAt(Instant.now().plusSeconds(900))
        }
        ObtainTokenFromAuthService strategy = strategyFor(clientId, flakyAuth)

        assertThrows(InvalidTokenCredentialsException, () -> strategy.getToken())
        strategy.getToken()

        assertEquals(2, tokenRequests.get())
    }

    @Test
    void testBlankTokenResponseIsRejected() {
        ObtainTokenFromAuthService strategy = strategyFor(uniqueClientId(), authReturning { "" })

        assertThrows(InvalidTokenCredentialsException, () -> strategy.getToken())
    }

    private HttpClient authReturning(Closure<String> respond) {
        [post: { String url, String body ->
            tokenRequests.incrementAndGet()
            respond()
        }] as HttpClient
    }

    private static ObtainTokenFromAuthService strategyFor(String clientId, HttpClient auth) {
        ObtainTokenFromAuthService strategy = new ObtainTokenFromAuthServiceFromParameter(clientId, "secret")
        strategy.setHttpClient(auth)
        strategy
    }

    private static String uniqueClientId() {
        UUID.randomUUID().toString()
    }

    private static String jwtExpiringAt(Instant expiry) {
        Base64.Encoder encoder = Base64.urlEncoder.withoutPadding()
        String header = encoder.encodeToString('{"alg":"RS256"}'.bytes)
        String payload = encoder.encodeToString("{\"exp\":${expiry.epochSecond},\"jti\":\"${UUID.randomUUID()}\"}".toString().bytes)
        "${header}.${payload}.signature".toString()
    }
}
