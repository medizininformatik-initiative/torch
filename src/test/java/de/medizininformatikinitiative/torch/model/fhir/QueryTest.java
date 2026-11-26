package de.medizininformatikinitiative.torch.model.fhir;

import org.junit.jupiter.api.Test;

import static de.medizininformatikinitiative.torch.model.fhir.QueryParams.stringValue;
import static org.assertj.core.api.Assertions.assertThat;

class QueryTest {

    @Test
    void encodedUrlEncodesValuesButNotTheSeparatorsBetweenParams() {
        var query = Query.of("Condition", QueryParams.of("code", stringValue("s|a,s|b"))
                .appendParam("subject", stringValue("Patient/a&b=c#d")));

        assertThat(query.encodedUrl()).isEqualTo("Condition?code=s%7Ca%2Cs%7Cb&subject=Patient%2Fa%26b%3Dc%23d");
    }

    @Test
    void encodedUrlWithoutParamsIsTheType() {
        assertThat(Query.ofType("Condition").encodedUrl()).isEqualTo("Condition");
    }
}
