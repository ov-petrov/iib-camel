package ru.petrovov.iib_camel.gravitee;

import io.gravitee.policy.api.PolicyConfiguration;

public class LabResponseHeaderConfiguration implements PolicyConfiguration {

    private String value = "hello-gravitee";

    public String getValue() {
        return value;
    }

    public void setValue(String value) {
        this.value = value;
    }
}
