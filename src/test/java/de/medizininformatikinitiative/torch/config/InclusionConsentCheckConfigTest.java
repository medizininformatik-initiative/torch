package de.medizininformatikinitiative.torch.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.medizininformatikinitiative.torch.service.InclusionConsentChecker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class InclusionConsentCheckConfigTest {

    static final ApplicationContextRunner RUNNER = new ApplicationContextRunner()
            .withUserConfiguration(InclusionConsentCheckConfig.class);

    @Test
    void isActiveIfEnabled() {
        // the beans' dependencies are missing here, so an active configuration fails to start
        RUNNER.withPropertyValues("torch.inclusion-consent-check.enabled=true")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void isInactiveIfNotEnabled() {
        RUNNER.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(InclusionConsentChecker.class));
    }

    @Test
    void isInactiveIfConsentCalculationIsDisabled() {
        RUNNER.withPropertyValues("torch.inclusion-consent-check.enabled=true", "torch.disableConsentCalculation=true")
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(InclusionConsentChecker.class));
    }

    @Test
    void consentSearchParamsRejectsSearchParamsNotMatchingTheDateFields(@TempDir Path dir) throws Exception {
        var typeToConsent = Files.writeString(dir.resolve("type_to_consent.json"),
                "{\"Condition\": \"Condition.recordedDate\", \"Patient\": \"\"}");
        var searchParamsFile = Files.writeString(dir.resolve("type_to_consent_search_param.json"),
                "{\"Patient\": \"birthdate\"}");
        var torchProperties = mock(TorchProperties.class);
        when(torchProperties.mapping()).thenReturn(new TorchProperties.Mapping(typeToConsent.toString()));
        var properties = new InclusionConsentCheckProperties(true, "mapping_fhir.json", searchParamsFile.toString(), 1,
                Duration.ofHours(24));

        assertThatThrownBy(() -> new InclusionConsentCheckConfig().consentSearchParams(new ObjectMapper(),
                torchProperties, properties))
                .isInstanceOf(IOException.class)
                .hasMessageContaining(searchParamsFile.toString())
                .hasMessageContaining("[Condition]")
                .hasMessageContaining("[Patient]");
    }
}
