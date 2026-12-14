/*
 * Copyright The OpenTelemetry Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package io.opentelemetry.javaagent.tooling.instrumentation.indy;

import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.nameStartsWith;
import static net.bytebuddy.matcher.ElementMatchers.not;

import io.opentelemetry.javaagent.extension.instrumentation.InstrumentationModule;
import io.opentelemetry.javaagent.extension.instrumentation.TypeTransformer;
import io.opentelemetry.javaagent.tooling.Utils;
import io.opentelemetry.javaagent.tooling.bytebuddy.ExceptionHandlers;
import java.io.IOException;
import java.util.function.BiFunction;
import java.util.function.Function;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.ClassFileLocator.Resolution;
import net.bytebuddy.matcher.ElementMatcher;

public final class IndyTypeTransformerImpl implements TypeTransformer {

  // Cavisson havoc check advice — chained after each OTel indy advice so the span and ThreadLocal
  // are already set by NDSpanProcessor.onStart() before this runs.
  // Uses inline=true (standard copy-paste): CavissonHavocCheckAdvice only references bootstrap
  // classes (CavissonHavocState), so no indy bootstrap mechanism is needed.
  private static final String CAVISSON_HAVOC_ADVICE =
      "com.cavisson.ndotel.CavissonHavocCheckAdvice";

  // Types whose methods must NOT receive the Cavisson havoc advice — same exclusion list as
  // TypeTransformerImpl. Extended at JVM startup via -Dcavisson.havoc.excluded.packages=pkg1.,pkg2.
  private static final ElementMatcher<TypeDescription> HAVOC_EXCLUDED_TYPES =
      buildHavocExclusionMatcher();

  private static ElementMatcher<TypeDescription> buildHavocExclusionMatcher() {
    String[] defaults = {
      "java.net.", // URLConnection, Socket, URL, openConnection, etc.
      "sun.net.", // JDK internal HTTP/FTP networking
      "javax.net.", // SSL/TLS socket factories
      "jdk.", // JDK 9+ module internals
      "com.sun.", // Oracle/Sun internal classes
      "sun.", // Legacy Sun internals
    };
    String prop = System.getProperty("cavisson.havoc.excluded.packages", "");
    ElementMatcher.Junction<TypeDescription> matcher = nameStartsWith(defaults[0]);
    for (int i = 1; i < defaults.length; i++) {
      matcher = matcher.or(nameStartsWith(defaults[i]));
    }
    if (!prop.isEmpty()) {
      for (String pkg : prop.split(",")) {
        String trimmed = pkg.trim();
        if (!trimmed.isEmpty()) {
          matcher = matcher.or(nameStartsWith(trimmed));
        }
      }
    }
    return matcher;
  }

  // Standard (non-indy) advice mapping for Cavisson advice — no IndyBootstrap, no module-specific
  // bootstrap arguments. Static because it has no per-module state.
  private static final Advice.WithCustomMapping CAVISSON_ADVICE_MAPPING =
      Advice.withCustomMapping()
          .with(
              new ForceDynamicallyTypedAssignReturnedFactory(
                  new Advice.AssignReturned.Factory().withSuppressed(Throwable.class)));

  private final Advice.WithCustomMapping adviceMapping;
  private AgentBuilder.Identified.Extendable agentBuilder;
  private final InstrumentationModule instrumentationModule;

  public IndyTypeTransformerImpl(
      AgentBuilder.Identified.Extendable agentBuilder, InstrumentationModule module) {
    this.agentBuilder = agentBuilder;
    this.instrumentationModule = module;
    this.adviceMapping =
        Advice.withCustomMapping()
            .with(
                new ForceDynamicallyTypedAssignReturnedFactory(
                    new Advice.AssignReturned.Factory().withSuppressed(Throwable.class)))
            .bootstrap(
                IndyBootstrap.getIndyBootstrapMethod(),
                IndyBootstrap.getAdviceBootstrapArguments(instrumentationModule),
                TypeDescription.Generic.Visitor.Generalizing.INSTANCE);
  }

  @Override
  public void applyAdviceToMethod(
      ElementMatcher<? super MethodDescription> methodMatcher,
      Function<Advice.WithCustomMapping, Advice.WithCustomMapping> mappingCustomizer,
      String adviceClassName) {
    // default strategy used by AgentBuilder.Transformer.ForAdvice
    AgentBuilder.PoolStrategy poolStrategy = AgentBuilder.PoolStrategy.Default.FAST;

    // OTel indy advice — inline=false (invokedynamic delegation to isolated classloader)
    agentBuilder =
        agentBuilder.transform(
            new AgentBuilder.Transformer.ForAdvice(mappingCustomizer.apply(adviceMapping))
                .advice(methodMatcher, adviceClassName)
                // change inline attribute for advice OnMethodEnter and OnMethodExit annotations to
                // false
                .with(new AdviceInliningPoolStrategy(poolStrategy, false))
                .include(getAdviceLocator(instrumentationModule.getClass().getClassLoader()))
                .withExceptionHandler(ExceptionHandlers.defaultExceptionHandler()));

    // Cavisson havoc advice — inline=true (bytecode copy), no indy bootstrap required.
    // CavissonHavocCheckAdvice only references CavissonHavocState (bootstrap class), so it is safe
    // to inline directly. Registered AFTER the OTel transformer so ByteBuddy applies it second,
    // producing: [OTel enter] → [Cavisson enter] → [body] → [Cavisson exit] → [OTel exit] (LIFO).
    agentBuilder =
        agentBuilder.transform(
            new AgentBuilder.Transformer.ForAdvice(CAVISSON_ADVICE_MAPPING)
                .include(
                    Utils.getBootstrapProxy(),
                    Utils.getAgentClassLoader(),
                    Utils.getExtensionsClassLoader())
                .with(new AdviceInliningPoolStrategy(poolStrategy, true))
                .withExceptionHandler(ExceptionHandlers.defaultExceptionHandler())
                .advice(
                    not(isDeclaredBy(HAVOC_EXCLUDED_TYPES)).and(methodMatcher),
                    CAVISSON_HAVOC_ADVICE));
  }

  private static ClassFileLocator getAdviceLocator(ClassLoader classLoader) {
    ClassFileLocator classFileLocator = ClassFileLocator.ForClassLoader.of(classLoader);
    return new AdviceLocator(
        classFileLocator,
        (slashClassName, bytes) -> {
          // verify that advice does not call VirtualField.find
          // NOTE: this check is here to help converting the advice for the indy instrumentation,
          // it can be removed once the conversion is completed
          VirtualFieldChecker.check(bytes);
          return bytes;
        });
  }

  @Override
  public void applyTransformer(AgentBuilder.Transformer transformer) {
    agentBuilder = agentBuilder.transform(transformer);
  }

  public AgentBuilder.Identified.Extendable getAgentBuilder() {
    return agentBuilder;
  }

  private static class AdviceLocator implements ClassFileLocator {
    private final ClassFileLocator delegate;
    private final BiFunction<String, byte[], byte[]> transform;

    AdviceLocator(ClassFileLocator delegate, BiFunction<String, byte[], byte[]> transform) {
      this.delegate = delegate;
      this.transform = transform;
    }

    @Override
    public Resolution locate(String name) throws IOException {
      Resolution resolution = delegate.locate(name);
      return new AdviceTransformingResolution(name, resolution, transform);
    }

    @Override
    public void close() throws IOException {
      delegate.close();
    }
  }

  private static class AdviceTransformingResolution implements Resolution {
    private final String name;
    private final Resolution delegate;
    private final BiFunction<String, byte[], byte[]> transform;

    AdviceTransformingResolution(
        String name, Resolution delegate, BiFunction<String, byte[], byte[]> transform) {
      this.name = name;
      this.delegate = delegate;
      this.transform = transform;
    }

    @Override
    public boolean isResolved() {
      return delegate.isResolved();
    }

    @Override
    public byte[] resolve() {
      byte[] bytes = delegate.resolve();
      return transform.apply(name, bytes);
    }
  }
}
