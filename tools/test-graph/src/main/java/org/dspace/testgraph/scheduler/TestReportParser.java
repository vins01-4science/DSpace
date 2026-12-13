package org.dspace.testgraph.scheduler;

import java.nio.file.Files;
import java.nio.file.Path;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.ErrorHandler;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/**
 * Parser for one Surefire/Failsafe XML report.
 *
 * <p>This is the single place that turns {@code TEST-<fqcn>.xml} into a verdict,
 * shared by {@link MavenTestRunner} and {@link ReportAggregator}. Parsing is
 * hardened: a report larger than {@link #MAX_REPORT_BYTES} is rejected without
 * being read, a DOCTYPE declaration is refused (no external entities), and the
 * parser never writes to stderr.</p>
 *
 * <p>Counters are read as {@code max(declared attribute, child element count)},
 * so a report cannot declare zero failures while carrying a failure child.
 * Counts are {@code long}: a huge attribute must not overflow, and negative or
 * non-numeric values are an invalid report.</p>
 *
 * @author Vincenzo Mecca (vins01-4science - vincenzo.mecca at 4science.com)
 */
final class TestReportParser {

    /** Upper bound for one XML report; anything larger is a verdict, not a parse. */
    static final long MAX_REPORT_BYTES = 64L * 1024 * 1024;

    /** Verdict carried by one report: a terminal state plus optional detail. */
    record ParsedReport(ExecutionState state, String failureMessage) {
    }

    private TestReportParser() {
    }

    /**
     * Parses one report.
     *
     * @throws Exception when the report is unreadable, malformed, too large or
     *     structurally invalid; callers turn that into a FAILED verdict
     */
    static ParsedReport parse(Path report) throws Exception {
        if (Files.size(report) > MAX_REPORT_BYTES) {
            throw new IllegalArgumentException(
                    "report is larger than " + MAX_REPORT_BYTES + " bytes");
        }
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setExpandEntityReferences(false);
        factory.setXIncludeAware(false);

        DocumentBuilder builder = factory.newDocumentBuilder();
        // Never let the parser write to stderr: a malformed report is a verdict.
        builder.setErrorHandler(new ErrorHandler() {
            @Override
            public void warning(SAXParseException exception) {
                // ignored
            }

            @Override
            public void error(SAXParseException exception) throws SAXException {
                throw exception;
            }

            @Override
            public void fatalError(SAXParseException exception) throws SAXException {
                throw exception;
            }
        });
        Document document = builder.parse(report.toFile());
        Element root = document.getDocumentElement();
        if (root == null || !"testsuite".equals(root.getTagName())) {
            throw new IllegalArgumentException("root element is not <testsuite>");
        }

        long tests = longAttributeOrCount(root, "tests", "testcase");
        long failures = longAttributeOrCount(root, "failures", "failure");
        long errors = longAttributeOrCount(root, "errors", "error");
        long skipped = longAttributeOrCount(root, "skipped", "skipped");

        if (failures > 0 || errors > 0) {
            return new ParsedReport(
                    ExecutionState.FAILED,
                    "report " + report.getFileName() + ": "
                            + failures + " failure(s), " + errors + " error(s)");
        }
        if (tests == 0) {
            // A selected class that executed nothing is not green.
            return new ParsedReport(
                    ExecutionState.FAILED,
                    "report " + report.getFileName() + ": no tests executed");
        }
        if (skipped >= tests) {
            return new ParsedReport(ExecutionState.SKIPPED, null);
        }
        return new ParsedReport(ExecutionState.DONE, null);
    }

    private static long longAttributeOrCount(
            Element root, String attribute, String elementName) {
        NodeList elements = root.getElementsByTagName(elementName);
        long count = elements.getLength();
        if (!root.hasAttribute(attribute)) {
            return count;
        }
        String value = root.getAttribute(attribute).trim();
        long declared;
        try {
            declared = Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    "invalid " + attribute + " attribute '" + value + "'", e);
        }
        if (declared < 0) {
            throw new IllegalArgumentException(
                    "negative " + attribute + " attribute '" + value + "'");
        }
        return Math.max(declared, count);
    }
}
