package com.tracewayapp.traceway.services.synthetics;

import com.tracewayapp.traceway.dto.synthetics.CheckIncidentResponse;
import com.tracewayapp.traceway.dto.synthetics.IncidentResponse;
import com.tracewayapp.traceway.dto.synthetics.OrganizationIncidentResponse;
import com.tracewayapp.traceway.models.synthetics.CheckIncident;
import com.tracewayapp.traceway.models.synthetics.OrgIncident;
import com.tracewayapp.traceway.repositories.transactional.IncidentUpdateRepository;
import com.tracewayapp.traceway.repositories.transactional.PostMortemRepository;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** Incidents with the number of their timeline entries and their post-mortem. */
@Service
public class IncidentViews {
    private final IncidentUpdateRepository incidentUpdateRepository;
    private final PostMortemRepository postMortemRepository;

    IncidentViews(IncidentUpdateRepository incidentUpdateRepository, PostMortemRepository postMortemRepository) {
        this.incidentUpdateRepository = incidentUpdateRepository;
        this.postMortemRepository = postMortemRepository;
    }

    public List<CheckIncidentResponse> ofCheck(List<CheckIncident> incidents) {
        List<Integer> ids = incidents.stream().map(CheckIncident::id).toList();
        Map<Integer, Integer> updates = incidentUpdateRepository.countByIncidentIds(ids);
        Map<Integer, Integer> postMortems = postMortemRepository.findIdsByIncident(ids);
        return incidents.stream().map(incident -> new CheckIncidentResponse(IncidentResponse.of(incident),
                updates.getOrDefault(incident.id(), 0), postMortems.get(incident.id()))).toList();
    }

    public List<OrganizationIncidentResponse> ofOrganization(List<OrgIncident> incidents) {
        List<Integer> ids = incidents.stream().map(OrgIncident::id).toList();
        Map<Integer, Integer> updates = incidentUpdateRepository.countByIncidentIds(ids);
        Map<Integer, Integer> postMortems = postMortemRepository.findIdsByIncident(ids);
        return incidents.stream().map(incident -> new OrganizationIncidentResponse(IncidentResponse.of(incident.incident()),
                incident.checkName(), incident.statusPageName(), updates.getOrDefault(incident.id(), 0),
                postMortems.get(incident.id()))).toList();
    }
}
