/*
 * Copyright The OpenTelemetry Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package io.opentelemetry.javaagent.bootstrap;

import javax.annotation.Nullable;

/**
 * Cavisson failure havoc state — bootstrap-classpath carrier.
 *
 * <p>Must be on the bootstrap classpath so the bytecode inlined from {@code
 * CavissonHavocCheckAdvice} can reference it from any application classloader. Bootstrap is the
 * parent of all classloaders, so this class is always visible.
 *
 * <p>{@link #message} is set once at SDK startup by {@code NDHavocBridge.initialize()} and written
 * per-request by {@code NDHavocBridge.set()} inside {@code NDSpanProcessor.onStart()}.
 */
public final class CavissonHavocState {

  /**
   * Per-thread failure havoc message. {@code null} = feature disabled (set to a non-null {@link
   * ThreadLocal} at startup by Cavisson ndotel). Written by {@code NDHavocBridge}; read by the
   * inlined {@code CavissonHavocCheckAdvice}.
   */
  @Nullable
  @SuppressWarnings("ThreadLocalUsage")
  public static volatile ThreadLocal<String> message = null;

  /**
   * Per-thread Business Transaction name ({@code cav.BT}) for the span currently being started.
   * Set from {@code NDSpanProcessor.onStart()} (extension classloader) via {@code
   * NDHavocBridge.setBtAndIp()} so that {@link #runHavocCheck} (bootstrap) can read it without
   * calling {@code Context.current()} — which uses a different {@link
   * io.opentelemetry.context.ContextStorage} instance from bootstrap than from the agent CL and
   * therefore always returns an empty context from this class.
   */
  @Nullable
  @SuppressWarnings("ThreadLocalUsage")
  public static volatile ThreadLocal<String> currentBt = null;

  /**
   * Per-thread Integration Point name ({@code cav.IP}) — counterpart of {@link #currentBt} for
   * outbound CLIENT spans.
   */
  @Nullable
  @SuppressWarnings("ThreadLocalUsage")
  public static volatile ThreadLocal<String> currentIp = null;

  /**
   * Per-thread span-kind flag: {@code "true"} if the current span is SERVER or CONSUMER,
   * {@code "false"} otherwise. Populated alongside {@link #currentBt}/{@link #currentIp} so
   * that {@link #runHavocCheck} can choose inbound vs outbound check without accessing the span.
   */
  @Nullable
  @SuppressWarnings("ThreadLocalUsage")
  public static volatile ThreadLocal<String> currentIsServer = null;

  /**
   * Marker exception thrown when failure havoc is active. Extends {@link RuntimeException} so it
   * is NOT caught by the {@code suppress = Error.class} clause on {@code
   * CavissonHavocCheckAdvice}, allowing it to propagate freely past the catch boundary and prevent
   * the instrumented method body from running.
   *
   * <p>Stack trace is suppressed via {@link #fillInStackTrace()} — synthetic exception, no real
   * failure location.
   */
  public static final class CavissonHavocException extends RuntimeException {

    public CavissonHavocException(String msg) {
      super(msg);
    }

    @Override
    public synchronized Throwable fillInStackTrace() {
      return this;
    }
  }

  /**
   * Sets the per-thread failure havoc message. Symmetric to {@code NDHavocBridge.set()} but
   * callable from bootstrap-visible code without a compile-time dependency on {@code NDHavocBridge}.
   *
   * <p>No-op when the feature is disabled ({@code message == null}).
   */
  public static void set(String msg) {
    ThreadLocal<String> local = message;
    if (local != null) {
      local.set(msg);
    }
  }

  /**
   * Single entry-point called from {@code CavissonHavocCheckAdvice.onEnter()} via reflection.
   *
   * <p>Reads {@code cav.BT} and {@code cav.IP} from the per-thread ThreadLocals populated by
   * {@code NDHavocBridge.setBtAndIp()} during {@code NDSpanProcessor.onStart()} — instead of
   * calling {@code Context.current()} here. {@code Context.current()} from a bootstrap class uses
   * a different {@code ContextStorage} instance than the agent/extension classloader and therefore
   * always returns an empty context, making span attribute reads impossible from bootstrap.
   *
   * @param declaringClass the instrumented class — printed for diagnostics
   * @param methodName     the instrumented method name — printed for diagnostics
   * @param ctx            output array length ≥ 2; populated with {@code [cav.BT, cav.IP]} for
   *                       {@code @Advice.Local} slots in {@code onExit}
   * @return a ready-to-throw {@link CavissonHavocException} if havoc applies, {@code null} if not
   */
  @Nullable
  public static RuntimeException runHavocCheck(
      Class<?> declaringClass, String methodName, String[] ctx) {

    // Read BT, IP, and span-kind from ThreadLocals set by NDSpanProcessor.onStart() on this thread.
    // These are set in the extension classloader which shares the same ContextStorage as the agent,
    // so no Context.current() call is needed here (and would not work reliably from bootstrap).
    ThreadLocal<String> btLocal = currentBt;
    ThreadLocal<String> ipLocal = currentIp;
    // ThreadLocal<String> serverLocal = currentIsServer;

    String cavBt = btLocal != null ? btLocal.get() : null;
    String cavIp = ipLocal != null ? ipLocal.get() : null;
    // boolean isServerOrConsumer = serverLocal != null && "true".equals(serverLocal.get());

    // System.out.println(
    //     "[CavissonHavoc] >>> onEnter"
    //         + " | class=" + declaringClass.getName()
    //         + " | method=" + methodName
    //         + " | cav.BT=" + cavBt
    //         + " | cav.IP=" + cavIp
    //         + " | spanKind=" + (isServerOrConsumer ? "SERVER/CONSUMER" : "CLIENT/PRODUCER/OTHER")
    //         + " | thread=" + Thread.currentThread().getName()
    //         + "(" + Thread.currentThread().getId() + ")");

    if (ctx != null && ctx.length >= 2) {
      ctx[0] = cavBt;
      ctx[1] = cavIp;
    }

    // Primary havoc decision: ThreadLocal set by NDSpanProcessor.onStart() when a rule matched.
    return checkAndClear();
  }

  /**
   * Reads the per-thread havoc message, clears it, and returns a ready-to-throw {@link
   * CavissonHavocException} — or {@code null} if no havoc is active on this thread.
   *
   * <p>Called reflectively from {@code CavissonHavocCheckAdvice.onEnter()} and {@code
   * CavissonHavocCheckAdvice.onExit()}. Returning the exception rather than throwing it avoids
   * {@link java.lang.reflect.InvocationTargetException} wrapping by {@code Method.invoke()}.
   */
  @Nullable
  public static RuntimeException checkAndClear() {
    ThreadLocal<String> local = message;
    if (local == null) {
      return null;
    }
    String msg = local.get();
    if (msg == null) {
      return null;
    }
    local.remove();
    return new CavissonHavocException("[Havoc] " + msg);
  }

  /**
   * Reads the per-thread havoc message and returns a ready-to-throw {@link CavissonHavocException}
   * — or {@code null} if no havoc is active — WITHOUT clearing the ThreadLocal.
   *
   * <p>Called reflectively from {@code Instrumenter.cavissonPeekHavoc()} inside {@code
   * startAndEnd()} so that the span is ended with ERROR status before the exception is thrown.
   * The ThreadLocal is left set so that {@code CavissonHavocCheckAdvice.onEnter()} can subsequently
   * read and clear it via {@link #checkAndClear()} (for the inside-enter-advice case where the
   * exception thrown from {@code startAndEnd()} is caught by {@code suppress=Throwable.class}).
   */
  @Nullable
  public static RuntimeException peekAndPrepare() {
    ThreadLocal<String> local = message;
    if (local == null) {
      return null;
    }
    String msg = local.get();
    if (msg == null) {
      return null;
    }
    return new CavissonHavocException("[Havoc] " + msg);
  }

  private CavissonHavocState() {}
}
