package com.maxoperf.jmeter.oauth2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DeviceLoginTest {
    private static String[] device(int expiresIn) {
        return new String[] {"200", "{\"device_code\":\"d\",\"user_code\":\"u\",\"interval\":1,"
                + "\"verification_uri\":\"http://idp/device\",\"expires_in\":" + expiresIn + "}"};
    }

    private static OAuth2Settings settings(Support.Stub stub) {
        OAuth2Settings s = Support.settings(stub.url);
        s.grantType = OAuth2Settings.DEVICE;
        s.deviceAuthorizationUrl = stub.url;
        return s;
    }

    @Test
    void transientPollFailuresDoNotAbortTheLogin() throws Exception {
        AtomicInteger polls = new AtomicInteger();
        try (Support.Stub stub = new Support.Stub(r -> {
            if (!r.body.contains("device_code=")) {
                return device(60);
            }
            switch (polls.incrementAndGet()) {
                case 1:
                    return new String[] {"503", "<html>"};
                case 2:
                    return new String[] {"429", "{\"error\":\"rate_limited\"}"};
                case 3:
                    throw new IllegalStateException("drop the connection");
                case 4:
                    try {
                        Thread.sleep(900); // longer than the client's timeout
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return new String[] {"500", ""};
                default:
                    return new String[] {"200", "{\"access_token\":\"at\"}"};
            }
        })) {
            assertEquals("at", DeviceLogin.run(settings(stub), new TokenClient(500), line -> { }).accessToken);
            assertEquals(5, polls.get());
        }
    }

    @Test
    void aServerThatStaysDownEndsAtTheDeadlineAndDenialIsImmediate() throws Exception {
        AtomicInteger polls = new AtomicInteger();
        String[] status = {"503"};
        try (Support.Stub stub = new Support.Stub(r -> {
            if (!r.body.contains("device_code=")) {
                return device(4);
            }
            polls.incrementAndGet();
            return new String[] {status[0], "{\"error\":\"access_denied\"}"};
        })) {
            assertEquals("OAuth2 token error [api]: status=503 error=access_denied", assertThrows(
                    OAuth2Exception.class,
                    () -> DeviceLogin.run(settings(stub), new TokenClient(5000), line -> { })).getMessage());
            assertEquals(2, polls.get(), "polls at 1 s and 3 s: backed off");
            status[0] = "400";
            polls.set(0);
            assertThrows(OAuth2Exception.class,
                    () -> DeviceLogin.run(settings(stub), new TokenClient(5000), line -> { }));
            assertEquals(1, polls.get());
        }
    }
}
