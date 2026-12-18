package com.parallels.jenkins;

import hudson.model.Label;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link AgentTemplate#generateVmName(Label)} and the
 * {@code vmNamePrefix} field bindings.
 */
@WithJenkins
class AgentTemplateTest {

    @Test
    void generateVmName_usesHistoricalJenkinsPrefix_whenPrefixUnset(JenkinsRule r) {
        AgentTemplate template = new AgentTemplate("macos-sonoma");

        assertEquals("", template.getVmNamePrefix(), "Prefix should default to empty");
        String name = template.generateVmName(Label.get("macos-sonoma"));
        assertTrue(name.matches("jenkins-macos-sonoma-\\d+"),
                "Unset prefix must reproduce the historical jenkins-<label>-<timestamp> name, got: " + name);
    }

    @Test
    void generateVmName_appliesPrefix_whenSet(JenkinsRule r) {
        AgentTemplate template = new AgentTemplate("macos-sonoma");
        template.setVmNamePrefix("ci-prod");

        assertEquals("ci-prod", template.getVmNamePrefix());
        String name = template.generateVmName(Label.get("macos-sonoma"));
        assertTrue(name.matches("ci-prod-macos-sonoma-\\d+"),
                "Set prefix must replace the 'jenkins' stem but keep the label, got: " + name);
    }

    @Test
    void setVmNamePrefix_trimsWhitespace(JenkinsRule r) {
        AgentTemplate template = new AgentTemplate("linux");
        template.setVmNamePrefix("  team-a  ");

        assertEquals("team-a", template.getVmNamePrefix(), "Surrounding whitespace must be trimmed");
        assertTrue(template.generateVmName(Label.get("linux")).matches("team-a-linux-\\d+"));
    }

    @Test
    void setVmNamePrefix_nullBecomesEmpty_andFallsBackToDefault(JenkinsRule r) {
        AgentTemplate template = new AgentTemplate("linux");
        template.setVmNamePrefix(null);

        assertEquals("", template.getVmNamePrefix());
        assertTrue(template.generateVmName(Label.get("linux")).matches("jenkins-linux-\\d+"),
                "A null/blank prefix must fall back to the default jenkins prefix");
    }

    @Test
    void setVmNamePrefix_blankFallsBackToDefault(JenkinsRule r) {
        AgentTemplate template = new AgentTemplate("linux");
        template.setVmNamePrefix("   ");

        assertEquals("", template.getVmNamePrefix(), "A whitespace-only prefix trims to empty");
        assertTrue(template.generateVmName(Label.get("linux")).matches("jenkins-linux-\\d+"));
    }
}
