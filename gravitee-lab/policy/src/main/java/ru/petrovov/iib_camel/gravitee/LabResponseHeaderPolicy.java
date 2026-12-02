package ru.petrovov.iib_camel.gravitee;

import io.gravitee.gateway.reactive.api.context.http.HttpPlainExecutionContext;
import io.gravitee.gateway.reactive.api.policy.http.HttpPolicy;
import io.reactivex.rxjava3.core.Completable;

public class LabResponseHeaderPolicy implements HttpPolicy {

    private static final String POLICY_ID = "lab-response-header";
    private static final String HEADER_NAME = "X-Lab-Policy";

    private final LabResponseHeaderConfiguration configuration;

    public LabResponseHeaderPolicy(LabResponseHeaderConfiguration configuration) {
        this.configuration = configuration;
    }

    @Override
    public String id() {
        return POLICY_ID;
    }

    @Override
    public Completable onResponse(HttpPlainExecutionContext context) {
        return Completable.fromRunnable(() -> context.response().headers().set(HEADER_NAME, configuration.getValue()));
    }
}
