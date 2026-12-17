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

package org.gradle.testing.spock

import org.gradle.integtests.fixtures.AbstractIntegrationSpec
import org.gradle.testing.retry.TestAttemptsFixture
import spock.lang.Issue
import spock.lang.PendingFeatureIf

/**
 * Retry of Spock tests. Subclasses provide the build that runs the tests with a certain version of Spock and test engine.
 */
abstract class AbstractSpockTestRetryIntegrationTest extends AbstractIntegrationSpec implements TestAttemptsFixture {

    def setup() {
        buildFile(buildConfiguration)
        writeAttemptsClass()
    }

    /**
     * The build script of a Groovy project that runs its tests with Spock.
     */
    abstract String getBuildConfiguration()

    /**
     * The build script of a library that contains a specification that the tests inherit from.
     */
    abstract String getLibraryBuildConfiguration()

    /**
     * Whether the tests of a specification run when an extension gives each of them a name of its own.
     * The JUnit Vintage engine does not run such a Spock 1 specification, whether its tests are retried or not.
     */
    boolean isRunsTestsRenamedByExtension() {
        true
    }

    /**
     * Whether the tests of a specification run when the specification only has tests that it inherits from a library.
     * The JUnit Vintage engine does not run such a Spock 1 specification, whether its tests are retried or not.
     */
    boolean isRunsSpecificationsWithOnlyTestsInheritedFromLibrary() {
        true
    }

    /**
     * Whether a test class whose static initializer failed is retried. Not yet implemented when this is {@code false}.
     */
    boolean isRetriesFailingStaticInitializers() {
        true
    }

    /**
     * Whether only the failed iterations of a feature are retried, because the test framework can select them exactly.
     * Otherwise, all tests of the class are retried when an iteration that is reported with its own name fails.
     */
    boolean isSelectsFailedIterationsExactly() {
        false
    }

    /**
     * How often a test ran that is in the same class as a failed iteration that is reported with its own name.
     */
    int getAttemptsOfTestsThatDidNotFail() {
        selectsFailedIterationsExactly ? 1 : 2
    }

    /**
     * The source of an extension {@code acme.ContextualTestExtension} for the annotation {@code acme.ContextualTest}
     * that adds {@code " [suffix]"} to the names of all tests of a class.
     */
    abstract String getContextualTestExtensionSource()

    def "handles failure in #lifecycle"() {
        given:
        buildFile << """
            test.retry.maxRetries = 1
        """
        file("src/test/groovy/acme/FlakyLifecycleTests.groovy") << """
            package acme

            class FlakyLifecycleTests extends spock.lang.Specification {
                def ${lifecycle}() {
                    Attempts.failUntil("lifecycle", 2)
                }

                def successTest() {
                    expect:
                    Attempts.record("successTest")
                }
            }
        """

        when:
        succeeds("test")

        then:
        attempts("lifecycle") == 2
        attempts("successTest") == successTestAttempts

        where:
        lifecycle     | successTestAttempts
        "setup"       | 1
        "setupSpec"   | 1
        "cleanup"     | 2
        "cleanupSpec" | 2
    }

    @PendingFeatureIf({ !instance.retriesFailingStaticInitializers })
    def "handles flaky static initializer that #description"() {
        given:
        buildFile << """
            test.retry.maxRetries = 2
        """
        file("src/test/groovy/acme/SomeSpec.groovy") << """
            package acme

            class SomeSpec extends spock.lang.Specification {
                static {
                    Attempts.failUntil("initializer", ${exhaust ? NEVER_PASSES : 3})
                }

                def someTest() {
                    expect:
                    Attempts.record("someTest")
                }
            }
        """

        when:
        if (exhaust) {
            fails("test")
        } else {
            succeeds("test")
        }

        then:
        attempts("initializer") == 3
        attempts("someTest") == (exhaust ? 0 : 1)

        where:
        exhaust << [true, false]
        description = exhaust ? "keeps failing" : "eventually passes"
    }

    def "retries all tests of a @Stepwise class"() {
        given:
        buildFile << """
            test.retry.maxRetries = 1
        """
        stepwiseTests("StepwiseTests")

        when:
        succeeds("test")

        then:
        attempts("StepwiseTests.parentTest") == 2
        attempts("StepwiseTests.childTest") == 2
        // skipped in the first round because childTest failed
        attempts("StepwiseTests.grandChildTest") == 1
    }

    @Issue("https://github.com/gradle/test-retry-gradle-plugin/issues/234")
    def "does not retry @Stepwise classes when max failures is reached"() {
        given:
        buildFile << """
            test.retry {
                maxRetries = 1
                maxFailures = 1
            }
        """
        stepwiseTests("StepwiseTests1")
        stepwiseTests("StepwiseTests2")

        when:
        fails("test")

        then:
        ["StepwiseTests1", "StepwiseTests2"].each {
            assert attempts("${it}.parentTest") == 1
            assert attempts("${it}.childTest") == 1
            assert attempts("${it}.grandChildTest") == 0
        }
    }

    def "retries the whole class when it matches the class retry criteria by name"() {
        given:
        buildFile << """
            test.retry {
                maxRetries = 1
                classRetry {
                    includeClasses.add('*FlakyTests')
                }
            }
        """
        threeTests("FlakyTests")

        when:
        succeeds("test")

        then:
        attempts("FlakyTests.parentTest") == 2
        attempts("FlakyTests.childTest") == 2
        attempts("FlakyTests.grandChildTest") == 2
    }

    def "retries the whole class when it is annotated with #retryAnnotation"() {
        given:
        buildFile << """
            dependencies {
                testImplementation 'com.gradle:develocity-testing-annotations:2.0'
                testImplementation 'com.gradle:gradle-enterprise-testing-annotations:1.1.2'
            }
            test.retry {
                maxRetries = 1
                classRetry {
                    includeAnnotationClasses.add('*CustomClassRetry')
                }
            }
        """
        file("src/test/groovy/acme/CustomClassRetry.groovy") << '''
            package acme

            import java.lang.annotation.ElementType
            import java.lang.annotation.Retention
            import java.lang.annotation.RetentionPolicy
            import java.lang.annotation.Target

            @Target(ElementType.TYPE)
            @Retention(RetentionPolicy.RUNTIME)
            @interface CustomClassRetry {
            }
        '''
        threeTests("FlakyTests", "@$retryAnnotation")

        when:
        succeeds("test")

        then:
        attempts("FlakyTests.parentTest") == 2
        attempts("FlakyTests.childTest") == 2
        attempts("FlakyTests.grandChildTest") == 2

        where:
        retryAnnotation << [
            "acme.CustomClassRetry",
            "com.gradle.enterprise.testing.annotations.ClassRetry",
            "com.gradle.develocity.testing.annotations.ClassRetry"
        ]
    }

    def "tracks a @Retry test method only once"() {
        given:
        buildFile << """
            test.retry.maxRetries = 1
        """
        file("src/test/groovy/acme/RetryTests.groovy") << '''
            package acme

            class RetryTests extends spock.lang.Specification {
                @spock.lang.Retry(count = 2)
                def "retried"() {
                    expect:
                    Attempts.record("retried") < 0
                }
            }
        '''

        when:
        fails("test")

        then:
        failure.assertHasCause("There were failing tests")
        // 3 executions by Spock in each of the 2 rounds
        attempts("retried") == 6
        outputDoesNotContain("could not be retried")
    }

    def "handles non-parameterized test names matching a parameterized name"() {
        given:
        buildFile << """
            test.retry.maxRetries = 1
        """
        file("src/test/groovy/acme/UnrollTests.groovy") << '''
            package acme

            class UnrollTests extends spock.lang.Specification {
                @spock.lang.Unroll
                def "test with #param"() {
                    expect:
                    Attempts.record("with-" + param)

                    where:
                    param << ['foo', 'bar']
                }

                def "test with c"() {
                    expect:
                    Attempts.failUntil("with-c", 2)
                }
            }
        '''

        when:
        succeeds("test")

        then:
        attempts("with-c") == 2
    }

    def "retries the failed iterations of unrolled tests"() {
        given:
        buildFile << """
            test.retry.maxRetries = 1
        """
        file("src/test/groovy/acme/UnrollTests.groovy") << '''
            package acme

            class UnrollTests extends spock.lang.Specification {

                def passingTest() {
                    expect:
                    Attempts.record("passingTest")
                }

                @spock.lang.Unroll
                def "unrolled"() {
                    expect:
                    Attempts.record("unrolled-" + param)
                    result

                    where:
                    param << ['foo', 'bar', 'baz']
                    result << [true, false, true]
                }

                @spock.lang.Unroll
                def "unrolled with param #p"() {
                    expect:
                    Attempts.record("named-" + p)
                    result

                    where:
                    p << ['foo', 'bar', 'baz']
                    result << [true, false, true]
                }

                @spock.lang.Unroll
                def "unrolled with param [#param]"() {
                    expect:
                    Attempts.record("bracketed-" + param)
                    result

                    where:
                    param << ['foo', 'bar', 'baz']
                    result << [true, false, true]
                }
            }
        '''

        when:
        fails("test")

        then:
        failure.assertHasCause("There were failing tests")
        attempts("passingTest") == attemptsOfTestsThatDidNotFail
        ["unrolled", "named", "bracketed"].each { feature ->
            assert attempts("${feature}-foo") == attemptsOfTestsThatDidNotFail
            assert attempts("${feature}-bar") == 2
            assert attempts("${feature}-baz") == attemptsOfTestsThatDidNotFail
        }
    }

    def "retries unrolled tests with a method call on the parameter in their name"() {
        given:
        buildFile << """
            test.retry.maxRetries = 1
        """
        file("src/test/groovy/acme/UnrollTests.groovy") << '''
            package acme

            class UnrollTests extends spock.lang.Specification {

                def passingTest() {
                    expect:
                    Attempts.record("passingTest")
                }

                @spock.lang.Unroll
                def "unrolled with param [#param.toString().toUpperCase()]"() {
                    expect:
                    Attempts.record("unrolled-" + param)
                    result

                    where:
                    param << ['foo', 'bar', 'baz']
                    result << [true, false, true]
                }
            }
        '''

        when:
        fails("test")

        then:
        failure.assertHasCause("There were failing tests")
        attempts("passingTest") == attemptsOfTestsThatDidNotFail
        attempts("unrolled-foo") == attemptsOfTestsThatDidNotFail
        attempts("unrolled-bar") == 2
        attempts("unrolled-baz") == attemptsOfTestsThatDidNotFail
    }

    def "retries unrolled tests with reserved regex characters in their name"() {
        given:
        buildFile << """
            test.retry.maxRetries = 1
        """
        file("src/test/groovy/acme/UnrollTests.groovy") << '''
            package acme

            class UnrollTests extends spock.lang.Specification {
                def passingTest() {
                    expect:
                    Attempts.record("passingTest")
                }

                @spock.lang.Unroll
                def "unrolled with param \\$.*=.?<>(){}[][^\\\\w]!+- {([#param1])} {([#param2])}"() {
                    expect:
                    Attempts.record("unrolled-" + param2)
                    result

                    where:
                    param1 << ['foo', 'param_1', 'param1$1']
                    param2 << ['foo', 'param_2', 'param2']
                    result << [false, false, false]
                }
            }
        '''

        when:
        fails("test")

        then:
        failure.assertHasCause("There were failing tests")
        attempts("passingTest") == attemptsOfTestsThatDidNotFail
        ["foo", "param_2", "param2"].each {
            assert attempts("unrolled-${it}") == 2
        }
    }

    @PendingFeatureIf({ !instance.runsTestsRenamedByExtension })
    def "retries unrolled tests with a name suffix added by an extension"() {
        given:
        buildFile << """
            test.retry.maxRetries = 1
        """
        contextualTestExtension()
        file("src/test/groovy/acme/UnrollTests.groovy") << '''
            package acme

            @spock.lang.Unroll
            @ContextualTest
            class UnrollTests extends spock.lang.Specification {

                @spock.lang.Unroll
                def passingTest() {
                    expect:
                    Attempts.record("passingTest")
                }

                def "unrolled [#param] with additional test context"() {
                    expect:
                    Attempts.record("unrolled-" + param)
                    result

                    where:
                    param << ['foo', 'bar', 'baz']
                    result << [false, true, false]
                }
            }
        '''

        when:
        fails("test")

        then:
        failure.assertHasCause("There were failing tests")
        attempts("passingTest") == attemptsOfTestsThatDidNotFail
        attempts("unrolled-foo") == 2
        attempts("unrolled-bar") == attemptsOfTestsThatDidNotFail
        attempts("unrolled-baz") == 2
    }

    @PendingFeatureIf({ !instance.runsTestsRenamedByExtension })
    def "retries unrolled tests of a super class with a name suffix added by an extension"() {
        given:
        buildFile << """
            test.retry.maxRetries = 1
        """
        contextualTestExtension()
        file("src/test/groovy/acme/UnrolledAbstractTests.groovy") << '''
            package acme

            @spock.lang.Unroll
            @ContextualTest
            abstract class UnrolledAbstractTests extends spock.lang.Specification {

                def "unrolled parent [#param] with additional test context"() {
                    expect:
                    Attempts.record("unrolled-" + param)
                    result

                    where:
                    param << ['foo', 'bar', 'baz']
                    result << [false, true, false]
                }
            }
        '''
        file("src/test/groovy/acme/InheritedTests.groovy") << '''
            package acme

            class InheritedTests extends UnrolledAbstractTests {

                def "inherited"() {
                    expect:
                    Attempts.record("inherited")
                }
            }
        '''

        when:
        fails("test")

        then:
        failure.assertHasCause("There were failing tests")
        attempts("inherited") == attemptsOfTestsThatDidNotFail
        attempts("unrolled-foo") == 2
        attempts("unrolled-bar") == attemptsOfTestsThatDidNotFail
        attempts("unrolled-baz") == 2
    }

    @PendingFeatureIf({ !instance.runsTestsRenamedByExtension })
    def "retries a failing test of a super class with a name suffix added by an extension"() {
        given:
        buildFile << """
            test.retry.maxRetries = 1
        """
        contextualTestExtension()
        file("src/test/groovy/acme/AbstractTest.groovy") << '''
            package acme

            @ContextualTest
            abstract class AbstractTest extends spock.lang.Specification {
                def "parent"() {
                    expect:
                    Attempts.failUntil("parent", 2)
                }
            }
        '''
        file("src/test/groovy/acme/sub/InheritedTest.groovy") << '''
            package acme.sub

            import acme.AbstractTest
            import acme.Attempts

            class InheritedTest extends AbstractTest {
                def "inherited"() {
                    expect:
                    Attempts.record("inherited")
                }
            }
        '''

        when:
        succeeds("test")

        then:
        attempts("parent") == 2
        attempts("inherited") == attemptsOfTestsThatDidNotFail
    }

    def "retries a failing test of a super class"() {
        given:
        buildFile << """
            test.retry.maxRetries = 1
        """
        file("src/test/groovy/acme/AbstractTest.groovy") << '''
            package acme

            abstract class AbstractTest extends spock.lang.Specification {
                def "parent"() {
                    expect:
                    Attempts.failUntil("parent", 2)
                }
            }
        '''
        file("src/test/groovy/acme/sub/InheritedTest.groovy") << '''
            package acme.sub

            import acme.AbstractTest
            import acme.Attempts

            class InheritedTest extends AbstractTest {
                def "inherited"() {
                    expect:
                    Attempts.record("inherited")
                }
            }
        '''

        when:
        succeeds("test")

        then:
        attempts("parent") == 2
        attempts("inherited") == 1
    }

    def "retries a parameterized test of a super class"() {
        given:
        buildFile << """
            test.retry.maxRetries = 1
        """
        file("src/test/groovy/acme/AbstractTest.groovy") << '''
            package acme

            @spock.lang.Unroll
            abstract class AbstractTest extends spock.lang.Specification {

                def "unrolled [#param] parent"() {
                    expect:
                    Attempts.failUntil("unrolled-" + param, 2)

                    where:
                    param << ['foo']
                }
            }
        '''
        file("src/test/groovy/acme/InheritedTest.groovy") << '''
            package acme

            class InheritedTest extends AbstractTest {

                def passingTest() {
                    expect:
                    Attempts.record("passingTest")
                }

                def "inherited"() {
                    expect:
                    Attempts.record("inherited")
                }
            }
        '''

        when:
        succeeds("test")

        then:
        attempts("unrolled-foo") == 2
        attempts("passingTest") == attemptsOfTestsThatDidNotFail
        attempts("inherited") == attemptsOfTestsThatDidNotFail
    }

    def "retries failing tests of a super class of a super class"() {
        given:
        buildFile << """
            test.retry.maxRetries = 1
        """
        file("src/test/groovy/acme/A.groovy") << '''
            package acme

            abstract class A extends spock.lang.Specification {
                def "a"() {
                    expect:
                    Attempts.failUntil("a", 2)
                }
            }
        '''
        file("src/test/groovy/acme/B.groovy") << """
            package acme

            abstract class B extends A {
                def "b"() {
                    expect:
                    Attempts.failUntil("b", ${NEVER_PASSES})
                }
            }
        """
        file("src/test/groovy/acme/C.groovy") << '''
            package acme

            class C extends B {
                def "c"() {
                    expect:
                    Attempts.record("c")
                }
            }
        '''

        when:
        fails("test")

        then:
        failure.assertHasCause("There were failing tests")
        attempts("a") == 2
        attempts("b") == 2
        attempts("c") == 1
    }

    @PendingFeatureIf({ !instance.runsSpecificationsWithOnlyTestsInheritedFromLibrary })
    def "retries a parameterized test inherited from a class on the test runtime classpath"() {
        given:
        settingsFile << """
            include 'dep'
        """
        file("dep/build.gradle") << libraryBuildConfiguration
        file("dep/src/main/groovy/acme/AbstractTest.groovy") << '''
            package acme

            class AbstractTest extends spock.lang.Specification {
                @spock.lang.Unroll
                def "unrolled [#param] parent"() {
                    expect:
                    if (!new File("attempts-unrolled.txt").exists()) {
                        new File("attempts-unrolled.txt").text = "x"
                        throw new RuntimeException("fail me!")
                    }
                    new File("attempts-unrolled.txt") << "x"

                    where:
                    param << ["foo"]
                }
            }
        '''
        buildFile << """
            test.retry.maxRetries = 1

            dependencies {
                testImplementation project(":dep")
            }
        """
        file("src/test/groovy/acme/B.groovy") << '''
            package acme

            class B extends AbstractTest {
            }
        '''

        when:
        succeeds("test")

        then:
        attempts("unrolled") == 2
    }

    @Issue("https://github.com/gradle/test-retry-gradle-plugin/issues/52")
    def "test that is skipped after failure is considered to be still failing"() {
        given:
        buildFile << """
            test.retry.maxRetries = 3
        """
        file("src/test/groovy/acme/Tests.groovy") << """
            package acme

            ${classAnnotation}
            class Tests extends spock.lang.Specification {

                @spock.lang.IgnoreIf({ Attempts.count("a") > 0 })
                def "a"() {
                    expect:
                    Attempts.failUntil("a", ${NEVER_PASSES})
                }
            }
        """

        when:
        fails("test")

        then:
        failure.assertHasCause("There were failing tests")
        attempts("a") == 1

        where:
        classAnnotation << ["", "@spock.lang.Unroll"]
    }

    def "build is successful if a test is ignored but never failed"() {
        given:
        buildFile << """
            test.retry.maxRetries = 2
        """
        file("src/test/groovy/acme/StepwiseTests.groovy") << '''
            package acme

            @spock.lang.Stepwise
            class StepwiseTests extends spock.lang.Specification {
                def "parentTest"() {
                    expect:
                    Attempts.failUntil("parentTest", 2)
                }

                @spock.lang.Ignore
                def "childTest"() {
                    expect:
                    Attempts.record("childTest")
                }
            }
        '''

        when:
        succeeds("test")

        then:
        attempts("parentTest") == 2
        attempts("childTest") == 0
    }

    def "handles flaky setup that prevents the retries of initially failed methods"() {
        given:
        buildFile << """
            test.retry.maxRetries = 2
        """
        file("src/test/groovy/acme/FlakySetupAndMethodTest.groovy") << '''
            package acme

            class FlakySetupAndMethodTest extends spock.lang.Specification {

                def setupSpec() {
                    Attempts.failOn("setup", 2)
                }

                def flakyTest() {
                    expect:
                    Attempts.failUntil("flakyTest", 2)
                }

                def successfulTest() {
                    expect:
                    Attempts.record("successfulTest")
                }
            }
        '''

        when:
        succeeds("test")

        then:
        attempts("setup") == 3
        attempts("flakyTest") == 2
        attempts("successfulTest") == 2
    }

    def "handles setup failure after cleanup failure"() {
        given:
        buildFile << """
            test.retry.maxRetries = 2
        """
        file("src/test/groovy/acme/FlakySetupAndMethodTest.groovy") << '''
            package acme

            class FlakySetupAndMethodTest extends spock.lang.Specification {

                def setupSpec() {
                    Attempts.failOn("setup", 2)
                }

                def cleanupSpec() {
                    Attempts.failUntil("cleanup", 2)
                }

                def flakyTest() {
                    expect:
                    Attempts.failUntil("flakyTest", 2)
                }

                def successfulTest() {
                    expect:
                    Attempts.record("successfulTest")
                }
            }
        '''

        when:
        succeeds("test")

        then:
        attempts("setup") == 3
        attempts("flakyTest") == 2
        attempts("successfulTest") == 2
    }

    def "retries tests with an @Unroll template different from the method name"() {
        given:
        buildFile << """
            test.retry.maxRetries = 1
        """
        file("src/test/groovy/acme/UnrollTemplateTest.groovy") << '''
            package acme

            class UnrollTemplateTest extends spock.lang.Specification {

                @spock.lang.Unroll("test for #a")
                def customUnroll() {
                    expect:
                    Attempts.record("unrolled-" + a)
                    Attempts.failUntil("customUnroll", 2)

                    where:
                    a << [1, 2]
                }

                def successfulTest() {
                    expect:
                    Attempts.record("successfulTest")
                }
            }
        '''

        when:
        succeeds("test")

        then:
        attempts("unrolled-1") == 2
        attempts("unrolled-2") == attemptsOfTestsThatDidNotFail
        attempts("successfulTest") == attemptsOfTestsThatDidNotFail
    }

    def "retries only matching unrolled methods if other methods match the template"() {
        given:
        buildFile << """
            test.retry.maxRetries = 1
        """
        file("src/test/groovy/acme/UnrollTemplateTest.groovy") << '''
            package acme

            class UnrollTemplateTest extends spock.lang.Specification {

                @spock.lang.Unroll("test for #a")
                def customUnroll() {
                    expect:
                    Attempts.record("unrolled-" + a)
                    Attempts.failUntil("customUnroll", 2)

                    where:
                    a << [1, 2]
                }

                def "test for c"() {
                    expect:
                    Attempts.record("c")
                }
            }
        '''

        when:
        succeeds("test")

        then:
        attempts("unrolled-1") == 2
        attempts("unrolled-2") == attemptsOfTestsThatDidNotFail
        attempts("c") == attemptsOfTestsThatDidNotFail
    }

    def "does not retry unrolled methods if another method matching their template failed"() {
        given:
        buildFile << """
            test.retry.maxRetries = 1
        """
        file("src/test/groovy/acme/UnrollTemplateTest.groovy") << '''
            package acme

            class UnrollTemplateTest extends spock.lang.Specification {

                @spock.lang.Unroll("test for #a")
                def customUnroll() {
                    expect:
                    Attempts.record("unrolled-" + a)

                    where:
                    a << [1, 2]
                }

                def "test for c"() {
                    expect:
                    Attempts.failUntil("c", 2)
                }
            }
        '''

        when:
        succeeds("test")

        then:
        // the failed test is selected on its own, so the unrolled iterations that match its name do not run again
        attempts("unrolled-1") == 1
        attempts("unrolled-2") == 1
        attempts("c") == 2
    }

    private void stepwiseTests(String name) {
        threeTests(name, "@spock.lang.Stepwise")
    }

    private void threeTests(String name, String annotation = "") {
        file("src/test/groovy/acme/${name}.groovy") << """
            package acme

            ${annotation}
            class ${name} extends spock.lang.Specification {
                def "parentTest"() {
                    expect:
                    Attempts.record("${name}.parentTest")
                }

                def "childTest"() {
                    expect:
                    Attempts.failUntil("${name}.childTest", 2)
                }

                def "grandChildTest"() {
                    expect:
                    Attempts.record("${name}.grandChildTest")
                }
            }
        """
    }

    private void contextualTestExtension() {
        file("src/test/groovy/acme/ContextualTest.groovy") << '''
            package acme

            import org.spockframework.runtime.extension.ExtensionAnnotation
            import java.lang.annotation.*

            @Retention(RetentionPolicy.RUNTIME)
            @Target([ElementType.TYPE])
            @Inherited
            @ExtensionAnnotation(ContextualTestExtension)
            @interface ContextualTest {
            }
        '''
        file("src/test/groovy/acme/ContextualTestExtension.groovy") << contextualTestExtensionSource
    }
}
