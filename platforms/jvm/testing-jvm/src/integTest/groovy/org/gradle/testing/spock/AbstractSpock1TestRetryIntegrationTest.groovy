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

import org.gradle.integtests.fixtures.AvailableJavaHomes
import org.gradle.integtests.fixtures.jvm.JavaToolchainFixture
import org.gradle.test.precondition.Requires
import org.gradle.test.preconditions.InstalledJdkTestPreconditions

/**
 * Retry of Spock 1 tests. Spock 1 and the Groovy version it needs do not run on the Java versions that Gradle runs on,
 * so the tests are compiled and run with a Java 11 toolchain.
 */
@Requires(InstalledJdkTestPreconditions.Java11HomeAvailable)
abstract class AbstractSpock1TestRetryIntegrationTest extends AbstractSpockTestRetryIntegrationTest implements JavaToolchainFixture {

    def setup() {
        executer.beforeExecute {
            withInstallations(AvailableJavaHomes.jdk11)
        }
    }

    /**
     * The dependencies and the configuration of the test task that select the test engine.
     */
    abstract String getTestEngineConfiguration()

    @Override
    String getBuildConfiguration() {
        """
            plugins {
                id("groovy")
            }

            ${mavenCentralRepository()}

            ${javaPluginToolchainVersion(11)}

            dependencies {
                testImplementation("org.codehaus.groovy:groovy:2.5.23")
                testImplementation("org.spockframework:spock-core:1.3-groovy-2.5")
            }

            ${testEngineConfiguration}
        """
    }

    @Override
    String getLibraryBuildConfiguration() {
        """
            plugins {
                id("groovy")
            }

            ${mavenCentralRepository()}

            ${javaPluginToolchainVersion(11)}

            dependencies {
                implementation("org.codehaus.groovy:groovy:2.5.23")
                implementation("org.spockframework:spock-core:1.3-groovy-2.5")
            }
        """
    }

    @Override
    String getContextualTestExtensionSource() {
        '''
            package acme

            import org.spockframework.runtime.extension.AbstractAnnotationDrivenExtension
            import org.spockframework.runtime.model.SpecInfo

            class ContextualTestExtension extends AbstractAnnotationDrivenExtension<ContextualTest> {

                @Override
                void visitSpecAnnotation(ContextualTest annotation, SpecInfo spec) {
                    spec.features.each { feature ->
                        feature.reportIterations = true
                        def currentNameProvider = feature.iterationNameProvider
                        feature.iterationNameProvider = {
                            def defaultName = currentNameProvider != null ? currentNameProvider.getName(it) : feature.name
                            defaultName + " [suffix]"
                        }
                    }
                }
            }
        '''
    }
}
