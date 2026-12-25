//go:build transactional_pg

package transactional

import pgrepo "github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional/pg"

var (
	AgentWriteEventRepository          = pgrepo.AgentWriteEventRepository
	AuthorizationCodeRepository        = pgrepo.AuthorizationCodeRepository
	CheckIncidentRepository            = pgrepo.CheckIncidentRepository
	ClientMetricGuardRepository        = pgrepo.ClientMetricGuardRepository
	CheckRunRepository                 = pgrepo.CheckRunRepository
	DashboardRepository                = pgrepo.DashboardRepository
	DashboardTemplateRepository        = pgrepo.DashboardTemplateRepository
	DeviceAuthorizationRepository      = pgrepo.DeviceAuthorizationRepository
	EscalationPolicyRepository         = pgrepo.EscalationPolicyRepository
	IncidentUpdateRepository           = pgrepo.IncidentUpdateRepository
	InvitationRepository               = pgrepo.InvitationRepository
	MetricRegistryRepository           = pgrepo.MetricRegistryRepository
	NotificationChannelRepository      = pgrepo.NotificationChannelRepository
	NotificationRuleCooldownRepository = pgrepo.NotificationRuleCooldownRepository
	NotificationRuleFiringRepository   = pgrepo.NotificationRuleFiringRepository
	NotificationRuleRepository         = pgrepo.NotificationRuleRepository
	NotificationRuleStateRepository    = pgrepo.NotificationRuleStateRepository
	OncallOverrideRepository           = pgrepo.OncallOverrideRepository
	OncallScheduleRepository           = pgrepo.OncallScheduleRepository
	OAuthSessionRepository             = pgrepo.OAuthSessionRepository
	OauthClientRepository              = pgrepo.OauthClientRepository
	OrganizationRepository             = pgrepo.OrganizationRepository
	OutboxRepository                   = pgrepo.OutboxRepository
	PageNotificationRepository         = pgrepo.PageNotificationRepository
	PageRepository                     = pgrepo.PageRepository
	PersonalAccessTokenRepository      = pgrepo.PersonalAccessTokenRepository
	PostMortemRepository               = pgrepo.PostMortemRepository
	ProjectRepository                  = pgrepo.ProjectRepository
	ProjectUserRoleRepository          = pgrepo.ProjectUserRoleRepository
	RefreshTokenRepository             = pgrepo.RefreshTokenRepository
	SavedFilterRepository              = pgrepo.SavedFilterRepository
	SetupPlanRepository                = pgrepo.SetupPlanRepository
	SetupTokenRepository               = pgrepo.SetupTokenRepository
	SLORepository                      = pgrepo.SLORepository
	StatusPageRepository               = pgrepo.StatusPageRepository
	SdkConfigRepository                = pgrepo.SdkConfigRepository
	SyntheticCheckRepository           = pgrepo.SyntheticCheckRepository
	SyntheticRunnerRepository          = pgrepo.SyntheticRunnerRepository
	TeamRepository                     = pgrepo.TeamRepository
	UserContactMethodRepository        = pgrepo.UserContactMethodRepository
	UserNotificationRuleRepository     = pgrepo.UserNotificationRuleRepository
	UserPreferenceRepository           = pgrepo.UserPreferenceRepository
	UserRepository                     = pgrepo.UserRepository
)
