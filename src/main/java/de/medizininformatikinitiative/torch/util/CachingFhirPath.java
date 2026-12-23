package de.medizininformatikinitiative.torch.util;

import ca.uhn.fhir.context.FhirContext;
import ca.uhn.fhir.fhirpath.FhirPathExecutionException;
import ca.uhn.fhir.fhirpath.IFhirPath;
import ca.uhn.fhir.fhirpath.IFhirPath.IParsedExpression;
import org.hl7.fhir.r4.model.Base;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Evaluates FHIRPath expressions and parses each distinct expression only once.
 *
 * <p>Safe for concurrent use: evaluation runs on a per-thread engine (see {@link FhirPathEngines}), while parsed
 * expressions are shared, since evaluating does not modify them. The cache is unbounded; the expressions come from
 * CRTDL attributes resolved against the StructureDefinitions, so their number stays small.
 */
public final class CachingFhirPath {

    private final ThreadLocal<IFhirPath> engine;
    private final ConcurrentHashMap<String, IParsedExpression> parsed = new ConcurrentHashMap<>();

    public CachingFhirPath(FhirContext ctx) {
        this.engine = FhirPathEngines.threadLocal(ctx);
    }

    /**
     * Evaluates {@code expression} on {@code src}.
     *
     * @throws FhirPathExecutionException if the expression cannot be parsed or evaluated
     */
    public List<Base> evaluate(Base src, String expression) {
        IFhirPath fhirPath = engine.get();
        return fhirPath.evaluate(src, parsed.computeIfAbsent(expression, expr -> parse(fhirPath, expr)), Base.class);
    }

    private static IParsedExpression parse(IFhirPath fhirPath, String expression) {
        try {
            return fhirPath.parse(expression);
        } catch (Exception e) {
            throw new FhirPathExecutionException("Invalid FHIRPath expression '" + expression + "': " + e.getMessage(), e);
        }
    }
}
