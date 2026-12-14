/*
 * Copyright The OpenTelemetry Authors
 * SPDX-License-Identifier: Apache-2.0
 */

package io.opentelemetry.javaagent.tooling.instrumentation;

import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.nameStartsWith;
import static net.bytebuddy.matcher.ElementMatchers.not;

import io.opentelemetry.javaagent.extension.instrumentation.TypeTransformer;
import io.opentelemetry.javaagent.tooling.Utils;
import io.opentelemetry.javaagent.tooling.bytebuddy.ExceptionHandlers;
import io.opentelemetry.javaagent.tooling.instrumentation.indy.AdviceInliningPoolStrategy;
import io.opentelemetry.javaagent.tooling.instrumentation.indy.ForceDynamicallyTypedAssignReturnedFactory;
import java.util.function.Function;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

final class TypeTransformerImpl implements TypeTransformer {
  // Cavisson havoc check advice — chained after each OTel advice so the span and ThreadLocal
  // are already set by NDSpanProcessor.onStart() before this runs.
  // Uses suppress = Error.class: CavissonHavocException (RuntimeException) is NOT an Error,
  // so it propagates past the catch(Error) boundary without going through ExceptionHandlers.
  private static final String CAVISSON_HAVOC_ADVICE =
      "com.cavisson.ndotel.CavissonHavocCheckAdvice";

  // Types whose methods must NOT receive the Cavisson havoc advice.
  // These are JDK/JRE internals and low-level framework classes that are never havoc targets;
  // inlining the advice into them adds unnecessary constant pool entries and per-call overhead.
  // Extended at JVM startup via: -Dcavisson.havoc.excluded.packages=pkg1.,pkg2.
  private static final ElementMatcher<TypeDescription> HAVOC_EXCLUDED_TYPES =
      buildHavocExclusionMatcher();

  private static ElementMatcher<TypeDescription> buildHavocExclusionMatcher() {
    String[] defaults = {
      "java.net.",   // URLConnection, Socket, URL, openConnection, etc.
      "java.util.",
      "sun.net.",    // JDK internal HTTP/FTP networking (HttpURLConnection impl, etc.)
      "javax.net.",  // SSL/TLS socket factories
      "jdk.",        // JDK 9+ module internals (jdk.internal.*, jdk.net.*, etc.)
      "com.sun.",    // Oracle/Sun internal classes
      "sun.",        // Legacy Sun internals (RMI, JAXP, crypto, etc.)
    };
    // Read additional package prefixes from system property (comma-separated)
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

  private AgentBuilder.Identified.Extendable agentBuilder;
  private final Advice.WithCustomMapping adviceMapping;

  TypeTransformerImpl(AgentBuilder.Identified.Extendable agentBuilder) {
    this.agentBuilder = agentBuilder;
    adviceMapping =
        Advice.withCustomMapping()
            .with(
                new ForceDynamicallyTypedAssignReturnedFactory(
                    new Advice.AssignReturned.Factory().withSuppressed(Throwable.class)));
  }

  @Override
  public void applyAdviceToMethod(
      ElementMatcher<? super MethodDescription> methodMatcher,
      Function<Advice.WithCustomMapping, Advice.WithCustomMapping> mappingCustomizer,
      String adviceClassName) {
    // default strategy used by AgentBuilder.Transformer.ForAdvice
    AgentBuilder.PoolStrategy poolStrategy = AgentBuilder.PoolStrategy.Default.FAST;

    agentBuilder =
        agentBuilder.transform(
            new AgentBuilder.Transformer.ForAdvice(mappingCustomizer.apply(adviceMapping))
                .include(
                    Utils.getBootstrapProxy(),
                    Utils.getAgentClassLoader(),
                    Utils.getExtensionsClassLoader())
                // set the advice "inline" attribute to true
                .with(new AdviceInliningPoolStrategy(poolStrategy, true))
                .withExceptionHandler(ExceptionHandlers.defaultExceptionHandler())
                .advice(methodMatcher, adviceClassName)
                // Exclude JDK/JRE internals and configurable packages from Cavisson havoc advice.
                // OTel tracing advice (above) is unaffected — it still runs on all matched methods.
                .advice(
                    not(isDeclaredBy(HAVOC_EXCLUDED_TYPES)).and(methodMatcher),
                    CAVISSON_HAVOC_ADVICE));
  }

  @Override
  public void applyTransformer(AgentBuilder.Transformer transformer) {
    agentBuilder = agentBuilder.transform(transformer);
  }

  AgentBuilder.Identified.Extendable getAgentBuilder() {
    return agentBuilder;
  }
}
