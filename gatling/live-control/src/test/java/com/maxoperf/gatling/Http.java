package com.maxoperf.gatling;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** Raw-socket HTTP client for tests: full control of Host and every other header. */
public final class Http {

  public static final class Response {
    public final int status;
    public final String headers;
    public final String body;

    private Response(String raw) {
      int split = raw.indexOf("\r\n\r\n");
      this.status = Integer.parseInt(raw.split(" ", 3)[1]);
      this.headers = raw.substring(0, split);
      this.body = raw.substring(split + 4);
    }
  }

  private Http() {}

  /** {@code headers} are full "Name: value" lines; Host and Content-Length are not added for you. */
  public static Response send(int port, String method, String path, String body, String... headers)
      throws IOException {
    byte[] payload = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
    StringBuilder head = new StringBuilder(method + " " + path + " HTTP/1.1\r\n");
    for (String header : headers) {
      head.append(header).append("\r\n");
    }
    if (body != null) {
      head.append("Content-Length: ").append(payload.length).append("\r\n");
    }
    head.append("Connection: close\r\n\r\n");
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(10_000);
      OutputStream out = socket.getOutputStream();
      out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
      out.write(payload);
      out.flush();
      InputStream in = socket.getInputStream();
      ByteArrayOutputStream received = new ByteArrayOutputStream();
      in.transferTo(received);
      return new Response(received.toString(StandardCharsets.UTF_8));
    }
  }

  public static Response get(int port) throws IOException {
    return send(port, "GET", "/state", null, "Host: localhost");
  }

  public static Response patch(int port, String body) throws IOException {
    return send(
        port, "PATCH", "/state", body, "Host: localhost", "Content-Type: application/json");
  }
}
