package de.medizininformatikinitiative.torch.model.management;

import ca.uhn.fhir.context.FhirContext;
import org.hl7.fhir.r4.model.Resource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

import static java.util.Objects.requireNonNull;

/**
 * A loaded resource held in a bundle, either as the parsed object or as its compact JSON encoding, which needs far
 * less memory. See {@link ResourceStorage} for how a resource is stored.
 */
public sealed interface StoredResource {

    /**
     * Returns the resource. Every call on an encoded resource parses it again and returns a new object.
     */
    Resource resource();

    /**
     * The parsed resource itself.
     */
    record Live(Resource resource) implements StoredResource {
        public Live {
            requireNonNull(resource);
        }
    }

    /**
     * The resource as UTF-8 JSON.
     */
    record Json(byte[] json) implements StoredResource {
        public Json {
            requireNonNull(json);
        }

        static Json of(Resource resource) {
            return new Json(encode(resource));
        }

        @Override
        public Resource resource() {
            return parse(json);
        }
    }

    /**
     * The resource as deflated UTF-8 JSON.
     */
    record Compressed(byte[] deflated) implements StoredResource {
        public Compressed {
            requireNonNull(deflated);
        }

        static Compressed of(Resource resource) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (DeflaterOutputStream deflater = new DeflaterOutputStream(out)) {
                deflater.write(encode(resource));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return new Compressed(out.toByteArray());
        }

        @Override
        public Resource resource() {
            try (InflaterInputStream inflater = new InflaterInputStream(new ByteArrayInputStream(deflated))) {
                return parse(inflater.readAllBytes());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private static byte[] encode(Resource resource) {
        return FhirContext.forR4Cached().newJsonParser()
                .setStripVersionsFromReferences(false)
                .encodeResourceToString(resource).getBytes(StandardCharsets.UTF_8);
    }

    private static Resource parse(byte[] json) {
        return (Resource) FhirContext.forR4Cached().newJsonParser().parseResource(new String(json, StandardCharsets.UTF_8));
    }
}
