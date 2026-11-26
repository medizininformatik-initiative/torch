package de.medizininformatikinitiative.torch.model.fhir;

import java.net.URLEncoder;
import java.util.stream.Collectors;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;

public record Query(String type, QueryParams params) {

    public Query {
        requireNonNull(type);
        requireNonNull(params);
    }

    public static Query of(String type, QueryParams params) {
        return new Query(type, params);
    }

    public static Query ofType(String type) {
        return new Query(type, QueryParams.EMPTY);
    }

    /**
     * Returns this query as a relative URL with every param value percent-encoded, so that characters like {@code &},
     * {@code #}, {@code %} or {@code +} in a value can neither change the structure of the URL nor be decoded as
     * something else.
     *
     * <p>Encoding {@link #toString()} as a whole is not possible: it would also encode the {@code ?}, {@code &} and
     * {@code =} that separate the params, and an {@code &} inside a value could no longer be told apart from one
     * between params. So each value is encoded on its own.
     *
     * @return {@code <type>?<name>=<encoded value>&...}, or only the type if there are no params
     */
    public String encodedUrl() {
        if (params.params().isEmpty()) {
            return type;
        }
        return type + "?" + params.params().stream()
                .map(param -> param.name() + "=" + URLEncoder.encode(param.value().toString(), UTF_8).replace("+", "%20"))
                .collect(Collectors.joining("&"));
    }

    @Override
    public String toString() {
        return params.params().isEmpty() ? type : type + "?" + params;
    }
}
