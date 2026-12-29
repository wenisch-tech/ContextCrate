package tech.wenisch.contextcrate.util;

/** The {@code User-Agent} sent to model endpoints, so their logs name ContextCrate instead of the JDK client. */
public final class OutboundUserAgent {
  public static final String VALUE = "ContextCrate";

  private OutboundUserAgent() {}
}
