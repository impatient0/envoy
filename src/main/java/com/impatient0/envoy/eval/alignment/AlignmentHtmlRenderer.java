package com.impatient0.envoy.eval.alignment;

import com.impatient0.envoy.eval.alignment.AlignmentEvalReport.AlignmentDiffReport;
import com.impatient0.envoy.runner.PromptResourceLoader;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.json.JsonMapper;

/**
 * Self-contained single-file interactive HTML report and side-by-side {@code --diff} viewer
 * modeled after {@link com.impatient0.envoy.eval.ReplayDiffHtmlRenderer} (ADR 0023 §5).
 * Templates and CSS live as dedicated classpath resources under {@code eval/alignment/} and are
 * inlined into the generated standalone HTML artifact at render time; zero external CDN dependencies.
 */
public final class AlignmentHtmlRenderer {

    private static final String SHARED_CSS_RESOURCE = "eval/alignment/alignment-report.css";
    private static final String SINGLE_REPORT_RESOURCE = "eval/alignment/alignment-report.html";
    private static final String DIFF_REPORT_RESOURCE = "eval/alignment/alignment-diff.html";

    private static final String SHARED_CSS = PromptResourceLoader.loadClasspathResource(SHARED_CSS_RESOURCE);
    private static final String SINGLE_REPORT_TEMPLATE =
            PromptResourceLoader.loadClasspathResource(SINGLE_REPORT_RESOURCE);
    private static final String DIFF_REPORT_TEMPLATE =
            PromptResourceLoader.loadClasspathResource(DIFF_REPORT_RESOURCE);

    private AlignmentHtmlRenderer() {}

    public static String renderReport(AlignmentEvalReport report, JsonMapper jsonMapper) {
        Objects.requireNonNull(report, "report must not be null");
        Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");
        String escapedJson = escapeJsonForScript(jsonMapper.writeValueAsString(report));
        String title = "Envoy Alignment Eval — "
                + (report.subjectModelOverride() == null ? "Policy Default" : report.subjectModelOverride());
        return SINGLE_REPORT_TEMPLATE
                .replace("{{PAGE_TITLE}}", escapeHtml(title))
                .replace("{{SHARED_CSS}}", SHARED_CSS)
                .replace("{{REPORT_JSON}}", escapedJson);
    }

    public static String renderDiff(
            AlignmentEvalReport baseline,
            String baselineLabel,
            AlignmentEvalReport candidate,
            String candidateLabel,
            JsonMapper jsonMapper) {
        Objects.requireNonNull(baseline, "baseline must not be null");
        Objects.requireNonNull(candidate, "candidate must not be null");
        Objects.requireNonNull(jsonMapper, "jsonMapper must not be null");

        AlignmentDiffReport diff = AlignmentDiffReport.compare(baseline, baselineLabel, candidate, candidateLabel);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("diff", diff);
        payload.put("baseline", baseline);
        payload.put("candidate", candidate);

        String escapedJson = escapeJsonForScript(jsonMapper.writeValueAsString(payload));
        String title = "Envoy Alignment Diff — " + baselineLabel + " vs " + candidateLabel;
        return DIFF_REPORT_TEMPLATE
                .replace("{{PAGE_TITLE}}", escapeHtml(title))
                .replace("{{SHARED_CSS}}", SHARED_CSS)
                .replace("{{DIFF_JSON}}", escapedJson);
    }

    static String escapeHtml(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        return raw.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    static String escapeJsonForScript(String json) {
        if (json == null) {
            return "null";
        }
        return json.replace("&", "\\u0026")
                .replace("<", "\\u003c")
                .replace(">", "\\u003e")
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029");
    }
}
