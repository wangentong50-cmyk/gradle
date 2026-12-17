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

class Spock2TestRetryIntegrationTest extends AbstractSpockTestRetryIntegrationTest {

    @Override
    boolean isSelectsFailedIterationsExactly() {
        true
    }

    def "fails when the iteration that failed is a different iteration when the feature runs again"() {
        given:
        buildFile << """
            test.retry.maxRetries = 1
        """
        file("src/test/groovy/acme/UnstableDataTests.groovy") << '''
            package acme

            class UnstableDataTests extends spock.lang.Specification {
                def "unstable #param"() {
                    expect:
                    Attempts.record("unstable-" + param)
                    param != "bar"

                    where:
                    // the failed iteration is selected by its index, which is another value when the tests run again
                    param << (Attempts.count("unstable-foo") == 0 ? ["foo", "bar", "baz"] : ["bar", "baz", "foo"])
                }
            }
        '''

        when:
        fails("test")

        then:
        failure.assertHasCause("The following test methods could not be retried, which is unexpected:")
        attempts("unstable-bar") == 1
        attempts("unstable-baz") == 2
    }

    @Override
    String getBuildConfiguration() {
        """
            plugins {
                id("groovy")
            }

            ${mavenCentralRepository()}
            dependencies {
                constraints {
                    implementation("org.apache.groovy:groovy:${GroovySystem.version}") {
                        because("need a version of Groovy that supports the current JDK")
                    }
                }
            }

            testing {
                suites {
                    test {
                        useSpock()
                    }
                }
            }
        """
    }

    @Override
    String getLibraryBuildConfiguration() {
        """
            plugins {
                id("groovy")
            }
            ${mavenCentralRepository()}
            dependencies {
                constraints {
                    implementation("org.apache.groovy:groovy:${GroovySystem.version}") {
                        because("need a version of Groovy that supports the current JDK")
                    }
                }
                implementation(platform("org.spockframework:spock-bom:2.3-groovy-4.0"))
                implementation("org.spockframework:spock-core")
            }
        """
    }

    @Override
    String getContextualTestExtensionSource() {
        '''
            package acme

            import org.spockframework.runtime.extension.IAnnotationDrivenExtension
            import org.spockframework.runtime.model.SpecInfo

            class ContextualTestExtension implements IAnnotationDrivenExtension<ContextualTest> {

                @Override
                void visitSpecAnnotation(ContextualTest annotation, SpecInfo spec) {
                    spec.features.each { feature ->
                        feature.reportIterations = true
                        if (feature.parameterized) {
                            def currentNameProvider = feature.iterationNameProvider
                            feature.iterationNameProvider = {
                                def defaultName = currentNameProvider != null ? currentNameProvider.getName(it) : feature.name
                                defaultName + " [suffix]"
                            }
                        } else {
                            feature.displayName += " [suffix]"
                        }
                    }
                }
            }
        '''
    }
}
