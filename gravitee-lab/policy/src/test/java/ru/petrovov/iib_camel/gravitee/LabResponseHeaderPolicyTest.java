package ru.petrovov.iib_camel.gravitee;

import io.gravitee.gateway.reactive.api.context.http.HttpPlainExecutionContext;
import io.reactivex.rxjava3.core.Completable;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class LabResponseHeaderPolicyTest {

    @Test
    void setsDefaultHeaderOnlyWhenSubscribed() {
        var configuration = new LabResponseHeaderConfiguration();
        var policy = new LabResponseHeaderPolicy(configuration);
        var context = mock(HttpPlainExecutionContext.class, RETURNS_DEEP_STUBS);

        Completable result = policy.onResponse(context);

        assertEquals("lab-response-header", policy.id());
        verifyNoInteractions(context);
        result.blockingAwait();
        verify(context.response().headers()).set("X-Lab-Policy", "hello-gravitee");
    }

    @Test
    void setsConfiguredValue() {
        var configuration = new LabResponseHeaderConfiguration();
        configuration.setValue("custom-value");
        var context = mock(HttpPlainExecutionContext.class, RETURNS_DEEP_STUBS);

        new LabResponseHeaderPolicy(configuration).onResponse(context).blockingAwait();

        verify(context.response().headers()).set("X-Lab-Policy", "custom-value");
    }
}
