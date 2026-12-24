package com.tracewayapp.traceway.monitors.api;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.tracewayapp.traceway.monitors.model.CheckIncident;
import com.tracewayapp.traceway.monitors.model.OrgIncident;
import com.tracewayapp.traceway.monitors.store.IncidentUpdateRepository;
import com.tracewayapp.traceway.monitors.store.PostMortemRepository;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;

import java.util.List;
import java.util.Map;

/** Incidents with the number of their timeline entries and their post-mortem. */
@Singleton
public final class IncidentViews {
    private final IncidentUpdateRepository incidentUpdateRepository;
    private final PostMortemRepository postMortemRepository;

    @Inject
    IncidentViews(IncidentUpdateRepository incidentUpdateRepository, PostMortemRepository postMortemRepository) {
        this.incidentUpdateRepository = incidentUpdateRepository;
        this.postMortemRepository = postMortemRepository;
    }

    public record OfCheck(@JsonUnwrapped CheckIncident incident, int updatesCount, Integer postMortemId) {}

    public record OfOrganization(@JsonUnwrapped OrgIncident incident, int updatesCount, Integer postMortemId) {}

    private record Extras(Map<Integer, Integer> updates, Map<Integer, Integer> postMortems) {
        static Extras of(IncidentUpdateRepository incidentUpdateRepository, PostMortemRepository postMortemRepository, Handle tx,
                List<Integer> ids) {
            return new Extras(incidentUpdateRepository.countByIncidentIds(tx, ids),
                    postMortemRepository.findIdsByIncident(tx, ids));
        }
    }

    List<OfCheck> ofCheck(Handle tx, List<CheckIncident> incidents) {
        Extras extras = Extras.of(incidentUpdateRepository, postMortemRepository, tx, incidents.stream().map(CheckIncident::id)
                .toList());
        return incidents.stream().map(incident -> new OfCheck(incident, extras.updates().getOrDefault(incident.id(), 0),
                extras.postMortems().get(incident.id()))).toList();
    }

    public List<OfOrganization> ofOrganization(Handle tx, List<OrgIncident> incidents) {
        Extras extras = Extras.of(incidentUpdateRepository, postMortemRepository, tx, incidents.stream().map(OrgIncident::id)
                .toList());
        return incidents.stream().map(incident -> new OfOrganization(incident, extras.updates().getOrDefault(incident.id(), 0),
                extras.postMortems().get(incident.id()))).toList();
    }
}
