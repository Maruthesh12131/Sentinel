package io.sentinel.impact;

import java.util.List;
import java.util.Set;

/** Detection output and impact evidence are deliberately separate. States contain no raw values. */
record ApplicationChange(String category, String type, String subject, String aspect,
                         String previous, String current, Set<TreeApiAnalyzer.MethodKey> baselineSeeds,
                         Set<TreeApiAnalyzer.MethodKey> modifiedSeeds, String evidence) {
    record Impact(ApplicationChange change, String status, List<String> methods,
                  List<String> endpoints, List<String> evidence) {}
}
