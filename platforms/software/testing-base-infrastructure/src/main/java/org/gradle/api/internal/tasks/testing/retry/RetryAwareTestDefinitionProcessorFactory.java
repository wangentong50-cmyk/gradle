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
import org.gradle.api.internal.tasks.testing.RequiresTestFrameworkTestDefinitionProcessor;
import org.gradle.api.internal.tasks.testing.TestCompleteEvent;
import org.gradle.api.internal.tasks.testing.TestDefinition;
import org.gradle.api.internal.tasks.testing.TestDefinitionProcessor;
import org.gradle.api.internal.tasks.testing.TestDescriptorInternal;
import org.gradle.api.internal.tasks.testing.TestResultProcessor;
import org.gradle.api.internal.tasks.testing.TestStartEvent;
import org.gradle.api.internal.tasks.testing.WorkerTestDefinitionProcessorFactory;
import org.gradle.api.tasks.testing.TestFailure;
import org.gradle.api.tasks.testing.TestMetadataEvent;
import org.gradle.api.tasks.testing.TestOutputEvent;
import org.gradle.internal.actor.ActorFactory;
import org.gradle.internal.id.IdGenerator;
import org.gradle.internal.time.Clock;
import org.jspecify.annotations.Nullable;

import java.io.Serializable;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Makes the test workers of a test framework report whether and how the failed tests of each test class are retried,
 * by attaching a {@link TestRetrySelector} to the failures of the classes that are not retried in the default way.
 *
 * <p>The decision needs the annotations of the test classes, which only the test workers have loaded.</p>
 */
public final class RetryAwareTestDefinitionProcessorFactory<D extends TestDefinition> implements WorkerTestDefinitionProcessorFactory<D>, Serializable {
    private final WorkerTestDefinitionProcessorFactory<D> delegate;
    private final TestRetryClassCriteria criteria;
    private final Map<String, Set<String>> uniqueIdsBySelectorClassName;

    /**
     * @param uniqueIdsBySelectorClassName the tests to run for a test class, for the classes whose failed tests can be selected by a unique identifier
     */
    public RetryAwareTestDefinitionProcessorFactory(WorkerTestDefinitionProcessorFactory<D> delegate, TestRetryClassCriteria criteria, Map<String, Set<String>> uniqueIdsBySelectorClassName) {
        this.delegate = delegate;
        this.criteria = criteria;
        this.uniqueIdsBySelectorClassName = new HashMap<String, Set<String>>();
        for (Map.Entry<String, Set<String>> entry : uniqueIdsBySelectorClassName.entrySet()) {
            this.uniqueIdsBySelectorClassName.put(entry.getKey(), new HashSet<String>(entry.getValue()));
        }
    }

    @Override
    public TestDefinitionProcessor<D> create(IdGenerator<?> idGenerator, ActorFactory actorFactory, Clock clock) {
        TestDefinitionProcessor<D> processor = delegate.create(idGenerator, actorFactory, clock);
        if (processor instanceof RetrySelectorAwareTestDefinitionProcessor) {
            ((RetrySelectorAwareTestDefinitionProcessor) processor).useRetrySelectors(uniqueIdsBySelectorClassName);
        }
        return new RetryAwareTestDefinitionProcessor<D>(processor, criteria);
    }

    private static final class RetryAwareTestDefinitionProcessor<D extends TestDefinition> implements RequiresTestFrameworkTestDefinitionProcessor<D> {
        private final TestDefinitionProcessor<D> delegate;
        private final TestRetryClassCriteria criteria;

        RetryAwareTestDefinitionProcessor(TestDefinitionProcessor<D> delegate, TestRetryClassCriteria criteria) {
            this.delegate = delegate;
            this.criteria = criteria;
        }

        @Override
        public void assertTestFrameworkAvailable() {
            if (delegate instanceof RequiresTestFrameworkTestDefinitionProcessor) {
                ((RequiresTestFrameworkTestDefinitionProcessor<D>) delegate).assertTestFrameworkAvailable();
            }
        }

        @Override
        public void startProcessing(TestResultProcessor resultProcessor) {
            // The test processors load the test classes with the context class loader
            TestClassRetryInspector inspector = new TestClassRetryInspector(Thread.currentThread().getContextClassLoader(), criteria);
            delegate.startProcessing(new RetrySelectingTestResultProcessor(resultProcessor, inspector));
        }

        @Override
        public void processTestDefinition(D testDefinition) {
            delegate.processTestDefinition(testDefinition);
        }

        @Override
        public void stop() {
            delegate.stop();
        }

        @Override
        public void stopNow() {
            delegate.stopNow();
        }
    }

    private static final class RetrySelectingTestResultProcessor implements TestResultProcessor {
        private final TestResultProcessor delegate;
        private final TestClassRetryInspector inspector;
        private final Map<Object, RunningTest> runningTests = new ConcurrentHashMap<Object, RunningTest>();
        private final Map<String, Boolean> retryableByClassName = new ConcurrentHashMap<String, Boolean>();
        private final Map<String, Boolean> retriedAsWholeByClassName = new ConcurrentHashMap<String, Boolean>();

        RetrySelectingTestResultProcessor(TestResultProcessor delegate, TestClassRetryInspector inspector) {
            this.delegate = delegate;
            this.inspector = inspector;
        }

        @Override
        public void started(TestDescriptorInternal test, TestStartEvent event) {
            runningTests.put(test.getId(), new RunningTest(test.getClassName(), event.getParentId()));
            delegate.started(test, event);
        }

        @Override
        public void completed(Object testId, TestCompleteEvent event) {
            runningTests.remove(testId);
            delegate.completed(testId, event);
        }

        @Override
        public void output(Object testId, TestOutputEvent event) {
            delegate.output(testId, event);
        }

        @Override
        public void failure(Object testId, TestFailure result) {
            delegate.failure(testId, DefaultTestFailure.withRetrySelector(result, retrySelectorFor(testId, result)));
        }

        /**
         * The selector that the class of the failed test asks for, which replaces the selector of the test framework.
         */
        @Nullable
        private TestRetrySelector retrySelectorFor(Object testId, TestFailure failure) {
            RunningTest test = runningTests.get(testId);
            if (test == null || test.className == null || test.className.isEmpty() || failure.getDetails().isAssumptionFailure()) {
                return null;
            }
            if (!isRetryable(test.className)) {
                return TestRetrySelector.notRetryable();
            }
            String classRetriedAsWhole = outermostClassRetriedAsWhole(test);
            return classRetriedAsWhole == null ? null : TestRetrySelector.wholeClass(classRetriedAsWhole);
        }

        @Nullable
        private String outermostClassRetriedAsWhole(RunningTest test) {
            RunningTest parent = test.parentId == null ? null : runningTests.get(test.parentId);
            if (parent != null) {
                String className = outermostClassRetriedAsWhole(parent);
                if (className != null) {
                    return className;
                }
            }
            return test.className != null && !test.className.isEmpty() && isRetriedAsWhole(test.className) ? test.className : null;
        }

        private boolean isRetryable(String className) {
            Boolean retryable = retryableByClassName.get(className);
            if (retryable == null) {
                retryable = inspector.isRetryable(className);
                retryableByClassName.put(className, retryable);
            }
            return retryable;
        }

        private boolean isRetriedAsWhole(String className) {
            Boolean retriedAsWhole = retriedAsWholeByClassName.get(className);
            if (retriedAsWhole == null) {
                retriedAsWhole = inspector.isRetriedAsWhole(className);
                retriedAsWholeByClassName.put(className, retriedAsWhole);
            }
            return retriedAsWhole;
        }

        @Override
        public void published(Object testId, TestMetadataEvent event) {
            delegate.published(testId, event);
        }
    }

    private static final class RunningTest {
        @Nullable
        private final String className;
        @Nullable
        private final Object parentId;

        RunningTest(@Nullable String className, @Nullable Object parentId) {
            this.className = className;
            this.parentId = parentId;
        }
    }
}
