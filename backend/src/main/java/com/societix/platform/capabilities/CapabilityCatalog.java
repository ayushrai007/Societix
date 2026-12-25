package com.societix.platform.capabilities;

import com.societix.platform.identity.domain.Role;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.Expression;
import org.springframework.security.access.expression.ExpressionUtils;
import org.springframework.security.access.expression.method.DefaultMethodSecurityExpressionHandler;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.util.SimpleMethodInvocation;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Every role-restricted endpoint and the expression that guards it, read from the live request
 * mappings and their {@code @PreAuthorize} annotations (SOC-51). The action key of an endpoint is its
 * method and path template, for example {@code POST /api/v1/payouts/{payoutId}/approve}, so it stays the
 * same for as long as the endpoint does.
 */
@Component
public class CapabilityCatalog {

    private final RequestMappingHandlerMapping mappings;
    private final DefaultMethodSecurityExpressionHandler expressions = new DefaultMethodSecurityExpressionHandler();
    private volatile List<Capability> capabilities;

    public CapabilityCatalog(@Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings) {
        this.mappings = mappings;
    }

    /** One guarded endpoint. */
    public record Capability(String action, String expression, Method method) {}

    /** Every guarded endpoint, sorted by path then method. */
    public List<Capability> capabilities() {
        List<Capability> loaded = capabilities;
        if (loaded == null) {
            loaded = load();
            capabilities = loaded;
        }
        return loaded;
    }

    /** The action keys {@code authentication} may call, sorted. */
    public List<String> allowedActions(Authentication authentication) {
        return capabilities().stream()
                .filter(capability -> allows(capability, () -> authentication))
                .map(Capability::action)
                .toList();
    }

    /** The roles whose holder alone may call {@code capability}. */
    public List<Role> rolesFor(Capability capability) {
        List<Role> roles = new ArrayList<>();
        for (Role role : Role.values()) {
            Authentication holder = new TestingAuthenticationToken("capability-matrix", null, role.authority());
            if (allows(capability, () -> holder)) {
                roles.add(role);
            }
        }
        return roles;
    }

    private boolean allows(Capability capability, Supplier<Authentication> authentication) {
        Expression expression = expressions.getExpressionParser().parseExpression(capability.expression());
        EvaluationContext context = expressions.createEvaluationContext(
                authentication, new SimpleMethodInvocation(null, capability.method()));
        return ExpressionUtils.evaluateAsBoolean(expression, context);
    }

    private List<Capability> load() {
        List<Capability> found = new ArrayList<>();
        mappings.getHandlerMethods().forEach((info, handler) -> {
            String expression = guard(handler);
            if (expression == null) {
                return;
            }
            for (String path : paths(info)) {
                for (String method : methods(info)) {
                    found.add(new Capability(method + " " + path, expression, handler.getMethod()));
                }
            }
        });
        found.sort(Comparator.comparing((Capability capability) -> capability.action().substring(
                        capability.action().indexOf(' ') + 1))
                .thenComparing(Capability::action));
        return List.copyOf(found);
    }

    private static String guard(HandlerMethod handler) {
        PreAuthorize onMethod = AnnotatedElementUtils.findMergedAnnotation(handler.getMethod(), PreAuthorize.class);
        if (onMethod != null) {
            return onMethod.value();
        }
        PreAuthorize onType = AnnotatedElementUtils.findMergedAnnotation(handler.getBeanType(), PreAuthorize.class);
        return onType == null ? null : onType.value();
    }

    private static Set<String> paths(RequestMappingInfo info) {
        return info.getPathPatternsCondition() != null
                ? info.getPathPatternsCondition().getPatternValues()
                : info.getPatternValues();
    }

    private static Set<String> methods(RequestMappingInfo info) {
        Set<String> methods = new LinkedHashSet<>();
        info.getMethodsCondition().getMethods().forEach(method -> methods.add(method.name()));
        if (methods.isEmpty()) {
            methods.add("ANY");
        }
        return methods;
    }
}
