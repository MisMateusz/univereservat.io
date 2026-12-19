package uni.rooms;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class MaturaScoring {
    record SubjectRule(long id, String subject, String level, double coefficient, boolean included, boolean required) {}
    record ExamScore(String subject, String level, double percent, double coefficient, double points) {}
    record Result(double points, double maximum, List<ExamScore> exams) {}

    private MaturaScoring() {}

    static Result calculate(List<SubjectRule> rules, Map<Long, String> submittedScores) {
        double points = 0;
        double maximum = 0;
        List<ExamScore> exams = new ArrayList<>();

        for (SubjectRule rule : rules) {
            if (!rule.included()) continue;
            if (!Double.isFinite(rule.coefficient()) || rule.coefficient() < 0) {
                throw new IllegalArgumentException("Exam coefficients must be finite and non-negative.");
            }
            maximum += 100 * rule.coefficient();
            if (rule.coefficient() == 0) continue;

            String raw = submittedScores.getOrDefault(rule.id(), "").trim();
            if (raw.isEmpty() && !rule.required()) continue;
            if (raw.isEmpty()) throw new IllegalArgumentException("A result is required for " + rule.subject() + ".");
            double percent;
            try {
                percent = Double.parseDouble(raw);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Enter a percentage from 0 to 100 for " + rule.subject() + ".");
            }
            if (!Double.isFinite(percent) || percent < 0 || percent > 100) {
                throw new IllegalArgumentException("Exam results must be between 0 and 100 percent.");
            }
            double examPoints = percent * rule.coefficient();
            points += examPoints;
            exams.add(new ExamScore(rule.subject(), rule.level(), percent, rule.coefficient(), examPoints));
        }

        if (maximum <= 0) throw new IllegalArgumentException("The faculty has no included matura subjects.");
        return new Result(points, maximum, List.copyOf(exams));
    }
}
