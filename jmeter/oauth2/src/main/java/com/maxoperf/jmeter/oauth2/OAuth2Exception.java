package com.maxoperf.jmeter.oauth2;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SSLException;
import org.apache.http.client.ClientProtocolException;
import org.apache.http.conn.UnsupportedSchemeException;

/** A token could not be obtained. The message never holds secrets, tokens or response bodies. */
public class OAuth2Exception extends Exception {
    private static final long serialVersionUID = 1L;

    private final String error;
    private final boolean retryable;
    private final AtomicBoolean logged = new AtomicBoolean();

    /** @param status HTTP status, 0 when there was no request, {@code connect_error} or {@code timeout} */
    OAuth2Exception(String refName, Object status, String error, Throwable cause) {
        super("OAuth2 token error [" + refName + "]: status=" + status + " error=" + sanitise(error), cause);
        this.error = sanitise(error);
        this.retryable = "timeout".equals(status) || "connect_error".equals(status) && transientFailure(cause)
                || status instanceof Integer && ((Integer) status == 429 || (Integer) status >= 500);
    }

    OAuth2Exception(String refName, Object status, String error) {
        this(refName, status, error, null);
    }

    /** A network failure; a bad URL, a bad argument or a TLS failure stays the same on every try. */
    private static boolean transientFailure(Throwable cause) {
        return cause instanceof IOException && !(cause instanceof SSLException
                || cause instanceof ClientProtocolException || cause instanceof UnsupportedSchemeException);
    }

    /** The {@code error} field is server-controlled: anything unusual is dropped as a whole. */
    private static String sanitise(String error) {
        return error.matches("[A-Za-z0-9_.-]{0,64}") ? error : "unrecognized";
    }

    public String error() {
        return error;
    }

    /** The request may well succeed later: no connection, a timeout, 429 or 5xx. Not TLS or argument errors. */
    boolean retryable() {
        return retryable;
    }

    /** True for the first caller only: the same instance is reused while a failure is cached. */
    public boolean claimLog() {
        return logged.compareAndSet(false, true);
    }
}
