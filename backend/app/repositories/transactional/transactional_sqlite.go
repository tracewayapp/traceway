//go:build !transactional_pg

package transactional

import sqliterepo "github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional/sqlite"

var (
	AgentWriteEventRepository          = sqliterepo.AgentWriteEventRepository
	AuthorizationCodeRepository        = sqliterepo.AuthorizationCodeRepository
	CheckIncidentRepository            = sqliterepo.CheckIncidentRepository
	ClientMetricGuardRepository        = sqliterepo.ClientMetricGuardRepository
	CheckRunRepository                 = sqliterepo.CheckRunRepository
	DashboardRepository                = sqliterepo.DashboardRepository
	DashboardTemplateRepository        = sqliterepo.DashboardTemplateRepository
	DeviceAuthorizationRepository      = sqliterepo.DeviceAuthorizationRepository
	EscalationPolicyRepository         = sqliterepo.EscalationPolicyRepository
	IncidentUpdateRepository           = sqliterepo.IncidentUpdateRepository
	InvitationRepository               = sqliterepo.InvitationRepository
	MetricRegistryRepository           = sqliterepo.MetricRegistryRepository
	NotificationChannelRepository      = sqliterepo.NotificationChannelRepository
	NotificationRuleCooldownRepository = sqliterepo.NotificationRuleCooldownRepository
	NotificationRuleFiringRepository   = sqliterepo.NotificationRuleFiringRepository
	NotificationRuleRepository         = sqliterepo.NotificationRuleRepository
	NotificationRuleStateRepository    = sqliterepo.NotificationRuleStateRepository
	OncallOverrideRepository           = sqliterepo.OncallOverrideRepository
	OncallScheduleRepository           = sqliterepo.OncallScheduleRepository
	OAuthSessionRepository             = sqliterepo.OAuthSessionRepository
	OauthClientRepository              = sqliterepo.OauthClientRepository
	OrganizationRepository             = sqliterepo.OrganizationRepository
	OutboxRepository                   = sqliterepo.OutboxRepository
	PageNotificationRepository         = sqliterepo.PageNotificationRepository
	PageRepository                     = sqliterepo.PageRepository
	PersonalAccessTokenRepository      = sqliterepo.PersonalAccessTokenRepository
	PostMortemRepository               = sqliterepo.PostMortemRepository
	ProjectRepository                  = sqliterepo.ProjectRepository
	ProjectUserRoleRepository          = sqliterepo.ProjectUserRoleRepository
	RefreshTokenRepository             = sqliterepo.RefreshTokenRepository
	SavedFilterRepository              = sqliterepo.SavedFilterRepository
	SetupPlanRepository                = sqliterepo.SetupPlanRepository
	SetupTokenRepository               = sqliterepo.SetupTokenRepository
	SLORepository                      = sqliterepo.SLORepository
	StatusPageRepository               = sqliterepo.StatusPageRepository
	SdkConfigRepository                = sqliterepo.SdkConfigRepository
	SyntheticCheckRepository           = sqliterepo.SyntheticCheckRepository
	SyntheticRunnerRepository          = sqliterepo.SyntheticRunnerRepository
	TeamRepository                     = sqliterepo.TeamRepository
	UserContactMethodRepository        = sqliterepo.UserContactMethodRepository
	UserNotificationRuleRepository     = sqliterepo.UserNotificationRuleRepository
	UserPreferenceRepository           = sqliterepo.UserPreferenceRepository
	UserRepository                     = sqliterepo.UserRepository
)
