package de.medizininformatikinitiative.torch.config;

import de.medizininformatikinitiative.torch.model.management.ResourceStorage;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@ConfigurationProperties(prefix = "torch")
@Validated
public record TorchProperties(
        @Valid Base base,
        @Valid Output output,
        @Valid Profile profile,
        @Valid Mapping mapping,
        @Valid Flare flare,
        @Valid Results results,
        @Min(value = 1, message = "Batch size must be at least 1") int batchsize,
        @Min(value = 1, message = "Max concurrency must be at least 1") int maxConcurrency,
        @Min(value = 1, message = "Buffer size must be at least 1") int bufferSize,
        @NotBlank(message = "Mappings file path is required") String mappingsFile,
        @NotBlank(message = "Concept tree file path is required") String conceptTreeFile,
        @NotBlank(message = "DSE mapping tree file path is required") String dseMappingTreeFile,
        @NotBlank(message = "Search Parameters file is required") String searchParametersFile,
        boolean useCql,
        boolean disableConsentCalculation,
        boolean enableEncounterShift,
        @Min(value = 0, message = "Encounter shift max days must be at least 0") int encounterShiftMaxDays,
        ResourceStorage resourceStorage
) {

    public TorchProperties {
        if (resourceStorage == null) {
            resourceStorage = ResourceStorage.LIVE;
        }
        if (!useCql) {
            if (flare == null) {
                throw new IllegalArgumentException("When useCql is false, flare.url must be a non-empty string");
            }
            if (ConfigUtils.isNotSet(flare.url())) {
                throw new IllegalArgumentException("When useCql is false, flare.url must be a non-empty string");
            }
        }
    }

    public record Base(@NotBlank(message = "Base URL is required") String url) {
        public Base {
            url = ConfigUtils.removeTrailingSlashes(url);
        }
    }

    public record Max(@Min(value = 1, message = "Max connections must be at least 1") int connections) {
    }

    public record Output(@Valid @NotNull(message = "File configuration is required") File file) {
        public record File(@Valid @NotNull(message = "Server configuration is required") Server server) {
            public record Server(@NotBlank(message = "Output server URL is required") String url) {
                public Server {
                    url = ConfigUtils.removeTrailingSlashes(url);
                    if (!url.startsWith("http://") && !url.startsWith("https://")) {
                        throw new IllegalArgumentException(
                                "torch.output.file.server.url must include a scheme (http:// or https://), got: " + url);
                    }
                }
            }
        }
    }

    public record Profile(@NotBlank(message = "Profile directory is required") String dir) {
    }

    public record Mapping(
            @NotBlank(message = "Type to consent mapping is required") String typeToConsent) {
    }


    public record Flare(String url, @Valid Max max) {
        public Flare {
            if (!ConfigUtils.isNotSet(url)) {
                url = ConfigUtils.removeTrailingSlashes(url);
            }
            if (max == null) {
                max = new Max(30);
            }
        }

        public record Max(@Min(value = 1, message = "Max idle time must be at least 1 second") int idleTimeSeconds) {
        }
    }

    public record Results(
            @NotBlank(message = "Results directory is required") String dir
    ) {
    }
}
