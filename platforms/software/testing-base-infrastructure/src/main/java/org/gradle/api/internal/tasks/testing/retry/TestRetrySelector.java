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

import org.jspecify.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Tells the build process whether and how a failed test is selected when it is retried, when a test worker knows more than the name of the test.
 *
 * <p>Attached to the failure of a test by a test worker.
 * It is consumed by the test retry in the build process and is not a result of the test.</p>
 */
public final class TestRetrySelector {

    /**
     * The ways a failed test is selected.
     */
    public enum Kind {
        /**
         * The failed test must not be retried.
         */
        NOT_RETRYABLE,
        /**
         * Exactly the failed test runs again, selected by its unique identifier for the test framework.
         */
        UNIQUE_ID,
        /**
         * All tests of a class run again.
         */
        WHOLE_CLASS,
        /**
         * Some methods of the class of the failed test run again.
         */
        METHODS
    }

    private final Kind kind;
    @Nullable
    private final String className;
    @Nullable
    private final String uniqueId;
    @Nullable
    private final String methodName;
    private final Set<String> relatedMethodNames;

    private TestRetrySelector(Kind kind, @Nullable String className, @Nullable String uniqueId, @Nullable String methodName, Set<String> relatedMethodNames) {
        this.kind = kind;
        this.className = className;
        this.uniqueId = uniqueId;
        this.methodName = methodName;
        this.relatedMethodNames = Collections.unmodifiableSet(new LinkedHashSet<String>(relatedMethodNames));
    }

    /**
     * The failed test must not be retried, and its failure is never resolved by a retry.
     */
    public static TestRetrySelector notRetryable() {
        return new TestRetrySelector(Kind.NOT_RETRYABLE, null, null, null, Collections.<String>emptySet());
    }

    /**
     * Exactly the failed test runs again, selected by its unique identifier for the test framework.
     *
     * @param selectorClassName the name of the test class that is the root of the test, which is the class that a test worker processes when it runs the test,
     * or {@code null} when there is no such class, in which case the test is selected by its name
     */
    public static TestRetrySelector uniqueId(@Nullable String selectorClassName, String uniqueId) {
        return new TestRetrySelector(Kind.UNIQUE_ID, selectorClassName, uniqueId, null, Collections.<String>emptySet());
    }

    /**
     * All tests of a class run again.
     *
     * @param className the name of the class, or {@code null} for the class of the failed test
     */
    public static TestRetrySelector wholeClass(@Nullable String className) {
        return new TestRetrySelector(Kind.WHOLE_CLASS, className, null, null, Collections.<String>emptySet());
    }

    /**
     * The given methods of the class of the failed test run again.
     *
     * @param methodName the method that runs the test, which may run other tests too, such as the other invocations of a parameterized test
     * @param relatedMethodNames the other methods that must run together with the method, such as the test methods that it depends on
     */
    public static TestRetrySelector methods(String methodName, Set<String> relatedMethodNames) {
        return new TestRetrySelector(Kind.METHODS, null, null, methodName, relatedMethodNames);
    }

    public Kind getKind() {
        return kind;
    }

    /**
     * For {@link Kind#UNIQUE_ID}, the name of the test class that a test worker processes when it runs the test, or {@code null} when there is no such class.
     * For {@link Kind#WHOLE_CLASS}, the name of the class to run again, or {@code null} for the class of the failed test.
     */
    @Nullable
    public String getClassName() {
        return className;
    }

    @Nullable
    public String getUniqueId() {
        return uniqueId;
    }

    @Nullable
    public String getMethodName() {
        return methodName;
    }

    public Set<String> getRelatedMethodNames() {
        return relatedMethodNames;
    }

    @Override
    public String toString() {
        return "TestRetrySelector{kind=" + kind + ", className=" + className + ", uniqueId=" + uniqueId + ", methodName=" + methodName + ", relatedMethodNames=" + relatedMethodNames + '}';
    }
}
