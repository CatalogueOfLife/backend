package life.catalogue.dw.jersey;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Date;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.Stream;

import javax.annotation.Nullable;

import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.Response;

/**
 * Conditional GET requests by date: a Last-Modified header and a 304 Not Modified for an unchanged If-Modified-Since.
 * Jersey evaluates the preconditions to the second, as http dates carry no fractions, and only for GET and HEAD.
 */
public class LastModified {

  private LastModified() {
  }

  /**
   * @return the latest of the given timestamps or null if there is none.
   *   They are read in the default time zone, the one postgres timestamps without a time zone are written in.
   */
  @Nullable
  public static Date latest(LocalDateTime... timestamps) {
    return Stream.of(timestamps)
      .filter(Objects::nonNull)
      .max(LocalDateTime::compareTo)
      .map(ts -> Date.from(ts.atZone(ZoneId.systemDefault()).toInstant()))
      .orElse(null);
  }

  /**
   * @param lastModified the date the resource last changed, null if unknown, which answers every request in full
   * @param ok builds the full response, it is not called for a 304 Not Modified or 412 Precondition Failed
   */
  public static Response respond(Request request, @Nullable Date lastModified, Supplier<Response.ResponseBuilder> ok) {
    if (lastModified == null) {
      return ok.get().build();
    }
    Response.ResponseBuilder rb = request.evaluatePreconditions(lastModified);
    if (rb == null) {
      rb = ok.get();
    }
    return rb.lastModified(lastModified).build();
  }
}
