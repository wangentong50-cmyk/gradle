/*
 * Copyright 2010 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.gradle.api.internal.tasks.testing.retry;

import org.gradle.api.internal.tasks.testing.DefaultTestFailure;
import org.gradle.api.internal.tasks.testing.TestCompleteEvent;
import org.gradle.api.internal.tasks.testing.TestDescriptorInternal;
import org.gradle.api.internal.tasks.testing.TestResultProcessor;
import org.gradle.api.internal.tasks.testing.TestStartEvent;
import org.gradle.api.internal.tasks.testing.filter.DefaultTestFilter;
import org.gradle.api.tasks.testing.TestFailure;
import org.gradle.api.tasks.testing.TestMetadataEvent;
import org.gradle.api.tasks.testing.TestOutputEvent;
import org.gradle.api.tasks.testing.TestResult;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Tracks the tests that failed across rounds of test execution, and reports all rounds as one test run.
 *
 * <p>Not covered: synthetic "passed" events for lifecycle failures.</p>
 */
public final class RetryTestResultProcessor implements TestResultProcessor {

    private static final Pattern PARAMETERIZED_SUFFIX_PATTERN = Pattern.compile("(?:\\([^)]*?\\))?(?:\\[[^]]*?])*$");

    static final Set<String> LIFECYCLE_FAILURE_TEST_NAMES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "classMethod", "executionError", "initializationError", "unnecessary Mockito stubbings"
    )));

    private final TestResultProcessor delegate;
    private final int maxFailures;
    private final boolean failOnSkippedAfterRetry;

    private boolean lastRetry;
    private boolean retried;
    private boolean hasNonRetryableFailures;

    private final Map<Object, TestDescriptorInternal> activeDescriptorsById = new HashMap<>();
    private final Map<Object, Object> parentIdByDescriptorId = new HashMap<>();
    private final Set<String> testClassesSeenInCurrentRound = new HashSet<>();
    // The outermost classes of the failed tests of the current round that are not selected by a unique identifier
    private final Set<String> outermostClassesWithOtherFailures = new HashSet<>();
    private TestNames currentRoundFailedTests = new TestNames();
    private TestNames previousRoundFailedTests = new TestNames();

    // The test workers attach a selector to the failures of the tests that are not selected by their name when they are retried.
    // For the failed tests that the test framework can select exactly:
    private Map<String, Map<String, TestRetrySelector>> currentRoundSelectors = new HashMap<>();
    private Map<String, Map<String, TestRetrySelector>> previousRoundSelectors = new HashMap<>();

    // For the failed tests that are retried by running methods that the test framework determines.
    // These tests are tracked by the name of their method, since the name of the test is not necessarily the same in each round.
    private Map<String, Map<String, Set<String>>> currentRoundRetryMethods = new HashMap<>();
    private Map<String, Map<String, Set<String>>> previousRoundRetryMethods = new HashMap<>();

    @Nullable
    private Object rootTestDescriptorId;
    @Nullable
    private TestCompleteEvent rootCompleteEvent;

    public RetryTestResultProcessor(TestResultProcessor delegate, int maxFailures, boolean failOnSkippedAfterRetry) {
        this.delegate = delegate;
        this.maxFailures = maxFailures;
        this.failOnSkippedAfterRetry = failOnSkippedAfterRetry;
    }

    /**
     * Completes the test run, after the last round.
     *
     * @param failuresResolved whether the failed tests are resolved, so that they do not fail the test run
     */
    public void close(boolean failuresResolved) {
        if (rootCompleteEvent != null && rootTestDescriptorId != null) {
            TestCompleteEvent completeEvent = failuresResolved
                ? TestCompleteEvent.withChildFailuresResolved(rootCompleteEvent.getEndTime())
                : rootCompleteEvent;
            delegate.completed(rootTestDescriptorId, completeEvent);
            rootTestDescriptorId = null;
            rootCompleteEvent = null;
        }
    }

    @Override
    public void started(TestDescriptorInternal descriptor, TestStartEvent testStartEvent) {
        if (rootTestDescriptorId == null) {
            rootTestDescriptorId = descriptor.getId();
            activeDescriptorsById.put(descriptor.getId(), descriptor);
            delegate.started(descriptor, testStartEvent);
        } else if (!descriptor.getId().equals(rootTestDescriptorId)) {
            activeDescriptorsById.put(descriptor.getId(), descriptor);
            if (testStartEvent.getParentId() != null) {
                parentIdByDescriptorId.put(descriptor.getId(), testStartEvent.getParentId());
            }
            String className = descriptor.getClassName();
            if (className != null && !className.isEmpty()) {
                testClassesSeenInCurrentRound.add(className);
            }
            delegate.started(descriptor, testStartEvent);
        }
    }

    @Override
    public void completed(Object testId, TestCompleteEvent testCompleteEvent) {
        if (testId.equals(rootTestDescriptorId)) {
            if (currentRoundFailedTests.isEmpty() && !previousRoundFailedTests.isEmpty()) {
                // failures that cannot be attributed to a class are not expected to be seen again
                previousRoundFailedTests.remove("", name -> true);
            }
            // swallow, the root is completed after the last round
            rootCompleteEvent = testCompleteEvent;
            return;
        } else {
            TestDescriptorInternal descriptor = activeDescriptorsById.remove(testId);
            if (descriptor != null && descriptor.getClassName() != null) {
                String className = descriptor.getClassName();
                String name = descriptor.getName();

                String trackedName = trackedNameInPreviousRound(className, name);
                boolean failedInPreviousRound = previousRoundFailedTests.remove(className, trackedName);
                if (failedInPreviousRound && testCompleteEvent.getResultType() == TestResult.ResultType.SKIPPED && failOnSkippedAfterRetry) {
                    addRetry(descriptor, trackedName, null);
                }

                // A lifecycle failure does not guarantee that the methods that failed previously are executed again.
                // The whole class is retried in that case, so forget method level failures of the previous round.
                if (isLifecycleFailure(name)) {
                    previousRoundFailedTests.remove(className, n -> true);
                }
                if (className.equals(name)) {
                    // class completed: lifecycle failures of the previous round have no descriptor of their own to be seen again
                    previousRoundFailedTests.remove(className, RetryTestResultProcessor::isLifecycleFailure);
                }
            }
        }
        delegate.completed(testId, testCompleteEvent);
    }

    @Override
    public void output(Object testId, TestOutputEvent testOutputEvent) {
        delegate.output(testId, testOutputEvent);
    }

    @Override
    public void published(Object testId, TestMetadataEvent event) {
        delegate.published(testId, event);
    }

    @Override
    public void failure(Object testId, TestFailure result) {
        // Assumption failures are reported as failures of skipped tests and must not cause a retry.
        if (!result.getDetails().isAssumptionFailure()) {
            TestDescriptorInternal descriptor = activeDescriptorsById.get(testId);
            if (descriptor != null) {
                TestRetrySelector retrySelector = result instanceof DefaultTestFailure ? ((DefaultTestFailure) result).getRetrySelector() : null;
                String className = descriptor.getClassName();
                if (className != null && !className.isEmpty()) {
                    if (retrySelector == null || retrySelector.getKind() != TestRetrySelector.Kind.NOT_RETRYABLE) {
                        addRetry(descriptor, descriptor.getName(), retrySelector);
                    } else {
                        hasNonRetryableFailures = true;
                    }
                } else if (isLifecycleFailure(descriptor.getName())) {
                    addRetry(descriptor, descriptor.getName(), retrySelector);
                } else {
                    // not a failure of a test, such as a failure of a test worker
                    hasNonRetryableFailures = true;
                }
            }
        }
        delegate.failure(testId, result);
    }

    private static boolean isLifecycleFailure(String name) {
        return LIFECYCLE_FAILURE_TEST_NAMES.contains(name);
    }

    /**
     * The name that a test of the previous round was tracked by, when this is the same test.
     */
    private String trackedNameInPreviousRound(String className, String name) {
        Map<String, Set<String>> retryMethods = previousRoundRetryMethods.get(className);
        if (retryMethods != null && !retryMethods.containsKey(name)) {
            for (String methodName : retryMethods.keySet()) {
                // an invocation of a parameterized test
                if (name.startsWith(methodName + "[")) {
                    return methodName;
                }
            }
        }
        return name;
    }

    /**
     * @param trackedName the name of the test, or the name that the test was tracked by in the previous round
     * @param retrySelector how the test worker wants the failed test to be selected, if it said so
     */
    private void addRetry(TestDescriptorInternal descriptor, String trackedName, @Nullable TestRetrySelector retrySelector) {
        TestRetrySelector retryMethods = retrySelector != null && retrySelector.getKind() == TestRetrySelector.Kind.METHODS ? retrySelector : null;
        // A test that did not fail in this round, for example because it was skipped, is retried as in the previous round
        Set<String> previousRetryMethods = previousRoundRetryMethods.getOrDefault(descriptor.getClassName(), Collections.emptyMap()).get(trackedName);
        if (retrySelector != null && retrySelector.getKind() == TestRetrySelector.Kind.WHOLE_CLASS) {
            currentRoundFailedTests.addClass(retrySelector.getClassName() != null ? retrySelector.getClassName() : descriptor.getClassName());
        } else if (retryMethods != null || previousRetryMethods != null) {
            String methodName = retryMethods != null ? retryMethods.getMethodName() : trackedName;
            Set<String> methods = new LinkedHashSet<>();
            methods.add(methodName);
            methods.addAll(retryMethods != null ? retryMethods.getRelatedMethodNames() : previousRetryMethods);
            currentRoundFailedTests.add(descriptor.getClassName(), methodName);
            currentRoundRetryMethods.computeIfAbsent(descriptor.getClassName(), ignored -> new HashMap<>())
                .computeIfAbsent(methodName, ignored -> new LinkedHashSet<>())
                .addAll(methods);
        } else {
            currentRoundFailedTests.add(descriptor.getClassName(), descriptor.getName());
            // A test that has no class for a test worker to process is selected by its name.
            // So is a failure that stands for a failure of the class, since the test that reports it does not run the tests of the class.
            TestRetrySelector selector = retrySelector != null && retrySelector.getKind() == TestRetrySelector.Kind.UNIQUE_ID && retrySelector.getClassName() != null && !isLifecycleFailure(descriptor.getName()) ? retrySelector : null;
            if (selector == null) {
                // A test that did not fail in this round, for example because it was skipped, is selected as in the previous round
                selector = previousRoundSelectors.getOrDefault(descriptor.getClassName(), Collections.emptyMap()).get(descriptor.getName());
            }
            if (selector != null) {
                currentRoundSelectors.computeIfAbsent(descriptor.getClassName(), ignored -> new HashMap<>()).put(descriptor.getName(), selector);
                return;
            }
        }
        String outermostClassName = outermostClassNameOf(descriptor);
        if (outermostClassName != null) {
            outermostClassesWithOtherFailures.add(outermostClassName);
        }
    }

    /**
     * The name of the outermost class that the test is part of, which is the class that a test worker processes when it runs the test.
     * This is not the class of the test when the class is nested or is part of a suite.
     */
    @Nullable
    private String outermostClassNameOf(TestDescriptorInternal descriptor) {
        String outermostClassName = null;
        TestDescriptorInternal current = descriptor;
        while (current != null) {
            String className = current.getClassName();
            if (className != null && !className.isEmpty()) {
                outermostClassName = className;
            }
            Object parentId = parentIdByDescriptorId.get(current.getId());
            current = parentId == null ? null : activeDescriptorsById.get(parentId);
        }
        return outermostClassName;
    }

    /**
     * Whether no further round should run.
     */
    public boolean lastRun() {
        return currentRoundFailedTests.isEmpty()
            || !previousRoundFailedTests.isEmpty()
            || lastRetry
            || (maxFailures > 0 && currentRoundFailedTests.size() >= maxFailures);
    }

    /**
     * Whether all tests that failed passed when they ran again.
     */
    public boolean isAllFailuresPassedOnRetry() {
        return retried && currentRoundFailedTests.isEmpty() && previousRoundFailedTests.isEmpty() && !hasNonRetryableFailures;
    }

    /**
     * Fails when tests that failed in the previous round did not run in the last round.
     */
    public void assertFailedTestsWereRetried() {
        if (!previousRoundFailedTests.isEmpty()) {
            throw new IllegalStateException("The following test methods could not be retried, which is unexpected:" +
                previousRoundFailedTests.asMap().entrySet().stream()
                    .flatMap(entry -> entry.getValue().stream().map(methodName -> "   " + entry.getKey() + "#" + methodName))
                    .collect(Collectors.joining("\n", "\n", "\n")));
        }
    }

    /**
     * Creates the filter that selects the test classes and tests that failed in the current round.
     * The tests that are selected exactly, see {@link #getRetrySelectors()}, are selected by their class here.
     */
    public DefaultTestFilter createRetryFilter() {
        DefaultTestFilter filter = new DefaultTestFilter();
        Set<String> classesSelectingByUniqueId = getRetrySelectors().keySet();
        for (Map.Entry<String, Set<String>> entry : currentRoundFailedTests.asMap().entrySet()) {
            String className = entry.getKey();
            Set<String> tests = entry.getValue();
            if (tests.isEmpty()) {
                filter.includeTestsMatching(className);
            } else if (tests.stream().anyMatch(LIFECYCLE_FAILURE_TEST_NAMES::contains)) {
                if (className.isEmpty()) {
                    testClassesSeenInCurrentRound.forEach(filter::includeTestsMatching);
                } else {
                    filter.includeTestsMatching(className);
                }
            } else {
                Map<String, TestRetrySelector> selectors = currentRoundSelectors.getOrDefault(className, Collections.emptyMap());
                Map<String, Set<String>> retryMethods = currentRoundRetryMethods.getOrDefault(className, Collections.emptyMap());
                for (String name : tests) {
                    TestRetrySelector selector = selectors.get(name);
                    if (retryMethods.containsKey(name)) {
                        for (String methodName : retryMethods.get(name)) {
                            filter.includeTest(className, methodName);
                        }
                    } else if (selector != null && classesSelectingByUniqueId.contains(selector.getClassName())) {
                        // The test worker selects the test, or the whole class when the test cannot be selected exactly
                        filter.includeTestsMatching(className);
                        filter.includeTestsMatching(selector.getClassName());
                    } else {
                        // strips trailing "(params)" and "[index]" suffixes so parameterized and dynamic tests are selected by method
                        filter.includeTest(className, PARAMETERIZED_SUFFIX_PATTERN.matcher(name).replaceAll(""));
                        filter.includeTest(className, name);
                    }
                }
            }
        }
        return filter;
    }

    /**
     * The failed tests of the current round that the test framework can select exactly, by the test class that a test worker processes.
     * A class is only included when all its failed tests, including those of its nested classes, can be selected this way.
     *
     * @return the unique identifiers of the tests to run for a test class
     */
    public Map<String, Set<String>> getRetrySelectors() {
        Map<String, Set<String>> uniqueIdsBySelectorClassName = new HashMap<>();
        Set<String> classesWithOtherFailures = new HashSet<>();
        for (Map.Entry<String, Set<String>> entry : currentRoundFailedTests.asMap().entrySet()) {
            String className = entry.getKey();
            Map<String, TestRetrySelector> selectors = currentRoundSelectors.getOrDefault(className, Collections.emptyMap());
            if (entry.getValue().isEmpty() || !selectors.keySet().containsAll(entry.getValue())) {
                classesWithOtherFailures.add(className);
            }
            for (String name : entry.getValue()) {
                TestRetrySelector selector = selectors.get(name);
                if (selector != null) {
                    uniqueIdsBySelectorClassName.computeIfAbsent(selector.getClassName(), ignored -> new HashSet<>()).add(selector.getUniqueId());
                }
            }
        }
        uniqueIdsBySelectorClassName.keySet().removeAll(outermostClassesWithOtherFailures);
        uniqueIdsBySelectorClassName.keySet().removeIf(selectorClassName ->
            classesWithOtherFailures.stream().anyMatch(className -> className.equals(selectorClassName) || className.startsWith(selectorClassName + "$"))
        );
        if (currentRoundFailedTests.asMap().containsKey("")) {
            // A failure that cannot be attributed to a class runs all classes again
            uniqueIdsBySelectorClassName.clear();
        }
        return uniqueIdsBySelectorClassName;
    }

    /**
     * Starts the next round.
     *
     * @param lastRetry whether no round follows the next one
     */
    public void reset(boolean lastRetry) {
        if (lastRun()) {
            throw new IllegalStateException("processor has completed");
        }
        this.retried = true;
        this.lastRetry = lastRetry;
        this.testClassesSeenInCurrentRound.clear();
        this.outermostClassesWithOtherFailures.clear();
        this.parentIdByDescriptorId.clear();
        this.previousRoundFailedTests = currentRoundFailedTests;
        this.currentRoundFailedTests = new TestNames();
        this.previousRoundSelectors = currentRoundSelectors;
        this.currentRoundSelectors = new HashMap<>();
        this.previousRoundRetryMethods = currentRoundRetryMethods;
        this.currentRoundRetryMethods = new HashMap<>();
        this.activeDescriptorsById.clear();
    }
}
