package com.agentops.aiopsagent.runner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;

/** Parses only counts and test identities; environment properties, output and credentials are not archived. */
public final class BuildTestReports {
    public record Suite(String name, int tests, int failures, int errors, int skipped) {}
    public record Report(String kind, int exitCode, int tests, int failures, int errors, int skipped, List<Suite> suites) {
        public boolean passed() { return exitCode == 0 && tests > skipped && failures == 0 && errors == 0
                && (!kind.equals("integration") || skipped == 0); }
    }
    public static Report read(Path folder, String kind, int exitCode) throws Exception {
        var suites = new ArrayList<Suite>();
        if (Files.isDirectory(folder)) {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            try (var files = Files.list(folder)) {
                var reports = files.filter(p -> p.getFileName().toString().matches("TEST-.*\\.xml")).sorted().toList();
                if (reports.size() > 1000) throw new IOException("Too many reports");
                for (var path : reports) {
                    RunnerFiles.regular(folder, path.getFileName().toString());
                    if (Files.size(path) > 4_000_000) throw new IOException("Oversized report");
                    var root = factory.newDocumentBuilder().parse(path.toFile()).getDocumentElement();
                    if (!root.getTagName().equals("testsuite")) throw new IOException("Invalid test report");
                    suites.add(new Suite(root.getAttribute("name"), number(root.getAttribute("tests")),
                            number(root.getAttribute("failures")), number(root.getAttribute("errors")), number(root.getAttribute("skipped"))));
                }
            }
        }
        return new Report(kind, exitCode, suites.stream().mapToInt(Suite::tests).sum(), suites.stream().mapToInt(Suite::failures).sum(),
                suites.stream().mapToInt(Suite::errors).sum(), suites.stream().mapToInt(Suite::skipped).sum(), List.copyOf(suites));
    }
    private static int number(String value) {
        int parsed = Integer.parseInt(value);
        if (parsed < 0 || parsed > 100_000) throw new IllegalArgumentException("Invalid test count");
        return parsed;
    }
}
