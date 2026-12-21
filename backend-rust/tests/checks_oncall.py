"""Route checks: pages, on-call schedules, teams, escalation policies, contact methods and the organization overview."""
import unittest

from checks import MISSING, Checks
from paging import setup
from server import PAGE

BROKEN = b'{"name":'
LARGE = "9999999999"
EMAIL = dict(methodType="email", config=dict(email="owner@example.com"))
SPACED = "2026-03-08 14:00:00Z"


def layer(**fields):
    return dict(dict(name="Day", rotationType="daily", rotationStart="2024-01-01", handoffTime="09:00",
                     userIds=[1]), **fields)


def step(*targets, delay=5):
    return dict(delayMinutes=delay, targets=list(targets) or [dict(type="user", id=1)])


class Oncall(Checks):
    def team(self, name="Primary", root=None, **options):
        return self.c.call("POST", f"{root or self.root}/teams", dict(name=name), status=201, **options)

    def schedule(self, name="Core", team=1, root=None, users=(1,), **options):
        body = dict(name=name, teamId=team, definition=dict(layers=[layer(userIds=list(users))]))
        return self.c.call("POST", f"{root or self.root}/schedules", body, status=201, **options)

    def policy(self, name="Night", root=None, user=1, **options):
        body = dict(name=name, definition=dict(steps=[step(dict(type="user", id=user))]))
        return self.c.call("POST", f"{root or self.root}/escalation-policies", body, status=201, **options)

    def elsewhere(self):
        """A team, a schedule and an escalation policy of another organization."""
        bundle = self.outsider()
        root, user = f"organizations/{bundle['organizations'][0]['id']}", bundle["user"]["id"]
        team = self.team(root=root, token=bundle["token"])
        schedule = self.schedule(team=team["id"], root=root, users=[user], token=bundle["token"])
        policy = self.policy(root=root, user=user, token=bundle["token"])
        return team["id"], schedule["id"], policy["id"], user

    def identifiers(self, method, path, body=None, *, found=200, **options):
        """Go reads the id, then loads the row, and only then reads the body."""
        for key, status in (("abc", 400), ("1.5", 400), ("999", 404), ("0", 404), ("-1", 404), (LARGE, 404)):
            self.ask(method, path.format(key), body, status=status, **options)
            if body is not None:
                self.ask(method, path.format(key), BROKEN, status=status, **options)
        if body is not None:
            self.ask(method, path.format(1), BROKEN, status=400, **options)
        elif found:
            self.ask(method, path.format("+1"), status=found, **options)


class Pages(Oncall):
    def state(self, page=1):
        return self.c.call("GET", f"pages/{page}", scoped=True)["page"]["status"]

    def test_list(self):
        for body in (BROKEN, {}, dict(status="open"), dict(pagination=dict(page=0, pageSize=50)),
                     dict(pagination=dict(page=1, pageSize=101)), dict(pagination=dict(page=1)),
                     dict(PAGE, status=5), dict(PAGE, status="closed"), dict(PAGE, status="OPEN")):
            self.ask("POST", "pages", body, status=400, scoped=True)
        for status in ("", "active", "open", "acknowledged", "resolved"):
            self.ask("POST", "pages", dict(PAGE, status=status), status=200, scoped=True)

    def test_for_issues(self):
        for body in (BROKEN, {}, dict(hashes=None), dict(hashes="abc"), dict(hashes=[1])):
            self.ask("POST", "pages/for-issues", body, status=400, scoped=True)
        self.ask("POST", "pages/for-issues", dict(hashes=["a"] * 101), status=422, scoped=True)
        for hashes in ([], ["a"] * 100):
            self.assertEqual(self.ask("POST", "pages/for-issues", dict(hashes=hashes), status=200, scoped=True),
                             dict(count=0))

    def test_bulk(self):
        setup(self.c, self.org)
        for action in ("acknowledge", "resolve"):
            path = f"pages/bulk-{action}"
            for body in (BROKEN, {}, dict(ids=[]), dict(ids=None), dict(ids=["a"]), dict(ids=1), b"null"):
                self.ask("POST", path, body, status=400, scoped=True)
            self.ask("POST", path, dict(ids=[1] * 101), status=422, scoped=True)
            self.ask("POST", path, dict(ids=[999] * 100), status=200, scoped=True)
        readonly = self.member("readonly")
        self.ask("POST", "pages/bulk-resolve", dict(ids=[1], archiveIssues="yes"), status=400, scoped=True)
        self.ask("POST", "pages/bulk-resolve", dict(ids=[1], archiveIssues=True), status=403, scoped=True,
                 token=readonly)
        self.assertEqual(self.state(), "open")
        self.assertEqual(self.ask("POST", "pages/bulk-acknowledge", dict(ids=[1, 1, 999], archiveIssues="yes"),
                                  status=200, scoped=True, token=readonly), dict(acknowledged=1))
        self.assertEqual(self.ask("POST", "pages/bulk-resolve", dict(ids=[999], archiveIssues=True), status=200,
                                  scoped=True, token=readonly), dict(resolved=0, archivedIssues=0))
        self.assertEqual(self.ask("POST", "pages/bulk-resolve", dict(ids=[1, 1, 999]), status=200, scoped=True,
                                  token=readonly), dict(resolved=1, archivedIssues=0))
        self.ask("POST", "pages/bulk-resolve", dict(ids=[1], archiveIssues=True), status=403, scoped=True,
                 token=readonly)
        self.assertEqual(self.ask("POST", "pages/bulk-resolve", dict(ids=[1], archiveIssues=True), status=200,
                                  scoped=True), dict(resolved=0, archivedIssues=1))

    def test_page(self):
        setup(self.c, self.org)
        self.identifiers("GET", "pages/{}", scoped=True)
        self.identifiers("POST", "pages/{}/acknowledge", scoped=True, found=None)
        self.identifiers("POST", "pages/{}/resolve", scoped=True, found=None)
        other = self.c.call("POST", "projects", dict(name="Second", framework="gin"), scoped=True, status=201)["id"]
        for method, path in (("GET", "pages/1"), ("POST", "pages/1/acknowledge"), ("POST", "pages/1/resolve")):
            self.ask(method, f"{path}?projectId={other}", status=404)
        self.ask("POST", f"pages/bulk-resolve?projectId={other}", dict(ids=[1]), status=200)
        self.assertEqual(self.state(), "open")

        readonly = self.member("readonly")
        self.ask("POST", "pages/1/resolve", dict(archiveIssue=True), status=403, scoped=True, token=readonly)
        self.assertEqual(self.state(), "open")
        for page, body in ((2, b'{"archiveIssue":true,'), (3, dict(archiveIssue="yes"))):
            self.c.call("POST", "notification-channels/1/test", {}, scoped=True)
            path = f"pages/{page}/resolve"
            self.ask("POST", path, dict(archiveIssue=True), status=422, scoped=True)
            self.ask("POST", path, dict(archiveIssue=True), status=422, scoped=True, token=readonly)
            self.assertEqual(self.state(page), "open")
            self.ask("POST", f"pages/{page}/acknowledge", status=200, scoped=True, token=readonly)
            self.ask("POST", path, dict(archiveIssue=True), status=422, scoped=True)
            self.assertEqual(self.ask("POST", path, body, status=200, scoped=True, token=readonly),
                             dict(message="Page resolved", archivedIssue=False))
            self.ask("POST", path, dict(archiveIssue=True), status=409, scoped=True)
            self.ask("POST", f"pages/{page}/acknowledge", status=409, scoped=True)
        self.assertEqual(self.ask("POST", "pages/1/resolve", dict(archiveIssue=True), status=200, scoped=True),
                         dict(message="Page resolved", archivedIssue=True))
        self.ask("POST", "pages/1/resolve", dict(archiveIssue=True), status=409, scoped=True, token=readonly)


class Schedules(Oncall):
    def refused(self, path, method="POST"):
        """Every body the schedule validation answers 422 for, in the order Go checks them."""
        self.schedule("Taken")
        base = dict(name="Next", teamId=1)
        team, _, _, user = self.elsewhere()
        bodies = [dict(base, name=""), dict(base, name="n" * 101), dict(base, teamId=99), dict(name="Next"),
                  dict(base, teamId=team), dict(base, name="Taken"),
                  dict(base, timezone="Mars/Olympus"), dict(base, timezone="utc\u0001"),
                  dict(base, definition=5), dict(base, definition=dict(layers=5)),
                  dict(base, definition=dict(schemaVersion=2)), dict(base, definition=dict(layers=[layer()] * 21))]
        bodies += [dict(base, definition=dict(layers=[layer(), layer(**fields)])) for fields in (
            dict(name=""), dict(rotationType="weekly"), dict(rotationType="weekly", handoffDay=8),
            dict(rotationType="custom"), dict(rotationType="custom", intervalDays=366),
            dict(rotationType="hourly"), dict(rotationType=""), dict(name='Odd "one"\n\u0001é', rotationType="x\ty"),
            dict(handoffTime="9am"), dict(handoffTime="24:00"), dict(handoffTime="09:00:00"), dict(handoffTime=""),
            dict(rotationStart="01/01/2024"), dict(rotationStart="2024-1-1"), dict(rotationStart="2024-02-30"), dict(rotationStart=""),
            dict(userIds=[]), dict(userIds=list(range(1, 52))), dict(userIds=[1, 1]),
            dict(restrictions=[dict(type="daily", startTime="09:00", endTime="17:00")] * 11),
            dict(restrictions=[dict(type="monthly", startTime="09:00", endTime="17:00")]),
            dict(restrictions=[dict(type="daily", startTime="9", endTime="17:00")]),
            dict(restrictions=[dict(type="daily", startTime="09:00", endTime="25:00")]),
            dict(restrictions=[dict(type="weekly", startTime="09:00", endTime="17:00")]),
            dict(restrictions=[dict(type="weekly", startTime="09:00", endTime="17:00", startDay=1, endDay=8)]),
            dict(userIds=[99]), dict(userIds=[1, user]))]
        for body in bodies:
            self.ask(method, path, body, status=422)
        return base

    def test_create(self):
        self.team()
        path = f"{self.root}/schedules"
        for body in (BROKEN, dict(name=5, teamId=1), dict(name="Next", teamId="1"), dict(name="Next", teamId=1.5),
                     dict(name="Next", teamId=1, timezone=5), b"[]"):
            self.ask("POST", path, body, status=400)
        base = self.refused(path)
        for extra in (dict(name=" "), dict(name="Empty", definition=None), dict(name="None", definition={}),
                      dict(name="Short", definition=dict(layers=[layer(handoffTime="9:00")])),
                      dict(name="Zone", timezone="Europe/Belgrade", definition=dict(schemaVersion=1, layers=[
                          layer(rotationType="weekly", handoffDay=7, restrictions=[
                              dict(type="weekly", startTime="00:00", endTime="23:59", startDay=1, endDay=7)])]))):
            self.ask("POST", path, dict(base, **extra), status=201)
        self.assertEqual(len(self.c.call("GET", path)["schedules"]), 6)

    def test_schedule(self):
        self.team()
        self.schedule()
        _, foreign, _, _ = self.elsewhere()
        path = self.root + "/schedules/{}"
        body = dict(name="Core", teamId=1)
        self.identifiers("GET", path)
        self.identifiers("PUT", path, body)
        self.identifiers("DELETE", path, found=None)
        self.identifiers("GET", path + "/timeline?from=2026-03-01T00:00:00Z&to=2026-03-08T00:00:00Z")
        for key, status in (("abc", 400), ("999", 404), (foreign, 404)):
            self.ask("GET", path.format(key) + "/timeline", status=status)
            self.ask("GET", path.format(key) + "/timeline?from=2026-03-08T00:00:00Z&to=2026-03-01T00:00:00Z",
                     status=status)
        for method in ("GET", "PUT", "DELETE"):
            self.ask(method, path.format(foreign), body, status=404)
        self.ask("PUT", path.format(foreign), BROKEN, status=404)
        self.ask("PUT", path.format(1), dict(name=5), status=400)
        self.ask("PUT", path.format(1), body, status=200)
        self.ask("DELETE", path.format(1), status=200)
        self.ask("DELETE", path.format(1), status=404)

    def test_update(self):
        self.team()
        self.schedule()
        path = f"{self.root}/schedules/1"
        self.refused(path, "PUT")
        self.assertEqual(self.c.call("GET", path)["schedule"]["name"], "Core")

    def test_overrides(self):
        self.team()
        self.schedule()
        self.schedule("Second")
        _, foreign, _, stranger = self.elsewhere()
        body = dict(userId=1, startAt="2026-03-08T14:00:00Z", endAt="2026-03-08T16:00:00Z")
        path = self.root + "/schedules/{}/overrides"
        self.identifiers("POST", path, body)
        self.ask("POST", path.format(foreign), body, status=404)
        self.ask("POST", path.format(foreign), BROKEN, status=404)
        path = path.format(1)
        for change in (dict(userId="1"), dict(startAt="tomorrow"), dict(startAt="2026-03-08"), dict(startAt=SPACED),
                       dict(startAt="2026-03-08t14:00:00z"), dict(endAt=5), dict(endAt="2026-03-08T16:00:00")):
            self.ask("POST", path, dict(body, **change), status=400)
        for change in (dict(endAt=body["startAt"]), dict(endAt="2026-03-08T13:59:59Z"), dict(startAt=None),
                       dict(endAt=None), dict(endAt="2026-04-07T14:00:00.001Z"), dict(userId=99),
                       dict(userId=stranger), dict(userId=0), dict(userId=None),
                       dict(userId=99, endAt="2026-05-08T14:00:00Z"), dict(userId=99, endAt=body["startAt"])):
            self.ask("POST", path, dict(body, **change), status=422)
        for change in ({}, dict(endAt="2026-04-07T14:00:00Z"), dict(startAt="2026-03-08T15:00:00+01:00")):
            self.ask("POST", path, dict(body, **change), status=201)

    def test_delete_override(self):
        self.team()
        self.schedule()
        self.schedule("Second")
        user, admin = self.member("user"), self.member("admin", "admin@example.com")
        _, foreign, _, _ = self.elsewhere()
        root = f"{self.root}/schedules"
        body = dict(userId=1, startAt="2026-03-08T14:00:00Z", endAt="2026-03-08T16:00:00Z")
        for _ in range(4):
            self.c.call("POST", f"{root}/1/overrides", body, status=201)
        self.c.call("POST", f"{root}/1/overrides", dict(body, userId=2), status=201)
        self.c.call("POST", f"{root}/1/overrides", body, status=201, token=user)
        self.c.call("POST", f"{root}/2/overrides", body, status=201)
        for schedule, override, status in (("abc", 1, 400), ("abc", "abc", 400), (1, "abc", 400), (1, "1.5", 400),
                                           (999, 1, 404), (999, "abc", 404), (foreign, 1, 404), (LARGE, 1, 404),
                                           (1, 999, 404), (1, 0, 404), (1, LARGE, 404), (1, 7, 404), (2, 1, 404)):
            for token in (None, user):
                self.ask("DELETE", f"{root}/{schedule}/overrides/{override}", status=status, token=token)
        self.ask("DELETE", f"{root}/1/overrides/1", status=403, token=user)
        self.ask("DELETE", f"{root}/1/overrides/1", status=403, token=self.member("readonly", "read@example.com"))
        self.ask("DELETE", f"{root}/2/overrides/7", status=403, token=user)
        self.ask("DELETE", f"{root}/1/overrides/5", status=200, token=user)
        self.ask("DELETE", f"{root}/1/overrides/6", status=200, token=user)
        self.ask("DELETE", f"{root}/1/overrides/1", status=200, token=admin)
        self.ask("DELETE", f"{root}/1/overrides/2", status=200)
        self.ask("DELETE", f"{root}/1/overrides/2", status=404)
        with self.database() as db:
            self.assertEqual(db.execute("SELECT group_concat(id) FROM oncall_overrides").fetchone()[0], "3,4,7")


class Teams(Oncall):
    def refused(self, path, method="POST"):
        taken = f"{self.root}/teams/{self.team('Taken')['id']}/projects"
        other = self.c.call("POST", "projects", dict(name="Second", framework="gin"), scoped=True, status=201)["id"]
        self.c.call("PUT", taken, dict(projectIds=[self.c.project, other]))
        _, _, _, stranger = self.elsewhere()
        base = dict(name="Next")
        for body in (dict(name=""), {}, dict(name="n" * 101), dict(name="Taken"), dict(name="taken"),
                     dict(name="Taken", memberUserIds=[99]),
                     dict(base, memberUserIds=[99]), dict(base, memberUserIds=[1, 1]),
                     dict(base, memberUserIds=[1, stranger]), dict(base, memberUserIds=[99, 99]),
                     dict(base, memberUserIds=[1, 1], projectIds=[MISSING]),
                     dict(base, projectIds=[MISSING]), dict(base, projectIds=[MISSING, MISSING]),
                     dict(base, projectIds=[other, MISSING]), dict(base, projectIds=[other]),
                     dict(base, projectIds=[self.c.project, other.upper()])):
            self.ask(method, path, body, status=422)

    def test_create(self):
        path = f"{self.root}/teams"
        for body in (BROKEN, dict(name=5), dict(name="Next", memberUserIds="1"), dict(name="Next", memberUserIds=["1"]),
                     dict(name="Next", projectIds=["abc"]), dict(name="Next", projectIds=[5]),
                     dict(name="Next", description=5), b"[]"):
            self.ask("POST", path, body, status=400)
        self.refused(path)
        self.assertEqual([team["name"] for team in self.c.call("GET", path)["teams"]], ["Taken"])
        for body in (dict(name=" "), dict(name="n" * 100, memberUserIds=None, projectIds=None),
                     dict(name=" taken ", memberUserIds=[], projectIds=[])):
            self.ask("POST", path, body, status=201)

    def test_team(self):
        self.team()
        foreign, _, _, _ = self.elsewhere()
        path = self.root + "/teams/{}"
        bodies = (("", dict(name="Primary")), ("/members", dict(userIds=[1])), ("/projects", dict(projectIds=[])))
        for suffix, body in bodies:
            self.identifiers("PUT", path + suffix, body)
            self.ask("PUT", path.format(foreign) + suffix, body, status=404)
            self.ask("PUT", path.format(foreign) + suffix, BROKEN, status=404)
        self.identifiers("DELETE", path, found=None)
        self.ask("DELETE", path.format(foreign), status=404)
        for suffix, body in (("", dict(name=5)), ("", dict(name="Primary", memberUserIds=["a"])),
                             ("", dict(name="Primary", projectIds=["abc"])), ("/members", dict(userIds="1")),
                             ("/members", dict(userIds=["1"])), ("/projects", dict(projectIds="abc")),
                             ("/projects", dict(projectIds=["abc"])), ("/projects", dict(projectIds=[5]))):
            self.ask("PUT", path.format(1) + suffix, body, status=400)
        for suffix, body in bodies + (("/members", {}), ("/projects", {}), ("/members", dict(userIds=None))):
            self.ask("PUT", path.format(1) + suffix, body, status=200)
        self.ask("DELETE", path.format(1), status=200)
        self.ask("DELETE", path.format(1), status=404)

    def test_update(self):
        self.team()
        path = f"{self.root}/teams/1"
        self.refused(path, "PUT")
        self.assertEqual(self.c.call("GET", f"{self.root}/teams")["teams"][0]["name"], "Primary")

    def test_members_and_projects(self):
        self.team()
        self.team("Second")
        other = self.c.call("POST", "projects", dict(name="Second", framework="gin"), scoped=True, status=201)["id"]
        self.c.call("PUT", f"{self.root}/teams/2/projects", dict(projectIds=[other]))
        _, _, _, stranger = self.elsewhere()
        path = f"{self.root}/teams/1"
        for users in ([99], [1, 1], [1, stranger], [0], [99, 99]):
            self.ask("PUT", path + "/members", dict(userIds=users), status=422)
        for projects in ([MISSING], [self.c.project, self.c.project], [other], [self.c.project, other],
                         [MISSING, MISSING], [other, other]):
            self.ask("PUT", path + "/projects", dict(projectIds=projects), status=422)
        self.ask("PUT", path + "/projects", dict(projectIds=[self.c.project.upper()]), status=200)
        team = self.c.call("GET", f"{self.root}/teams")["teams"][0]
        self.assertEqual((team["members"], [project["projectId"] for project in team["projects"]]),
                         ([], [self.c.project]))


class Policies(Oncall):
    def refused(self, path, method="POST"):
        self.policy("Taken")
        self.team()
        self.schedule()
        self.c.call("POST", "notification-channels", dict(name="Page", channelType="escalation",
                    config=dict(policyId=1)), status=201, scoped=True)
        self.c.call("POST", "notification-channels", dict(name="Hook", channelType="webhook",
                    config=dict(url="https://example.invalid/hook")), status=201, scoped=True)
        team, schedule, _, stranger = self.elsewhere()
        with self.database() as db, db:
            db.execute("INSERT INTO projects(id,name,token,framework,created_at) SELECT ?,'Loose','loose',framework,"
                       "created_at FROM projects", (MISSING,))
            loose = db.execute("""INSERT INTO notification_channels(project_id,name,channel_type,config,enabled,
                created_at,updated_at) SELECT ?,'Loose',channel_type,config,enabled,created_at,updated_at
                FROM notification_channels WHERE id=2""", (MISSING,)).lastrowid
        base = dict(name="Next")
        bodies = [dict(name=""), dict(name="  "), {}, dict(name="n" * 101), dict(name="Taken"), dict(name=" taken "),
                  base, dict(base, definition="steps"), dict(base, definition=dict(steps=5)),
                  dict(base, definition=dict(schemaVersion=2, steps=[step()])), dict(base, definition={}),
                  dict(base, definition=dict(steps=[])), dict(base, definition=dict(steps=[step()] * 11))]
        bodies += [dict(base, definition=dict(steps=[step()], **fields)) for fields in (
            dict(repeatCount=6), dict(repeatCount=-1), dict(urgency="now"), dict(urgency="High"))]
        bodies += [dict(base, definition=dict(steps=[step(), extra])) for extra in (
            dict(delayMinutes=5, targets=[]), dict(delayMinutes=5), step(*[dict(type="user", id=1)] * 11),
            step(delay=0), step(delay=1441), dict(targets=[dict(type="user", id=1)]),
            step(dict(type="schedule", id=99)), step(dict(type="schedule", id=schedule)),
            step(dict(type="team", id=99)), step(dict(type="team", id=team)),
            step(dict(type="user", id=99)), step(dict(type="user", id=stranger)),
            step(dict(type="channel", id=99)), step(dict(type="channel", id=1)), step(dict(type="channel", id=loose)),
            step(dict(type="robot", id=1)), step(dict(type='ro"bot\n\u0001é', id=1)), step(dict(id=1)),
            step(dict(type="User", id=1)))]
        for body in bodies:
            self.ask(method, path, body, status=422)
        return base

    def test_create(self):
        path = f"{self.root}/escalation-policies"
        for body in (BROKEN, dict(name=5), b"[]",
                     b'{"name":"Next","definition":{"steps":}'):
            self.ask("POST", path, body, status=400)
        base = self.refused(path)
        every = step(dict(type="user", id=1), dict(type="team", id=1), dict(type="schedule", id=1),
                     dict(type="channel", id=2), delay=1440)
        for extra in (dict(definition=dict(steps=[step()] * 10, repeatCount=5, urgency="low")),
                      dict(name="All", definition=dict(schemaVersion=1, steps=[every], urgency="auto")),
                      dict(name="Other", definition=dict(steps=[step(delay=1)], urgency=""))):
            self.ask("POST", path, dict(base, **extra), status=201)
        self.assertEqual(len(self.c.call("GET", path)["policies"]), 4)

    def test_policy(self):
        self.policy()
        _, _, foreign, _ = self.elsewhere()
        path = self.root + "/escalation-policies/{}"
        body = dict(name="Night", definition=dict(steps=[step()]))
        self.identifiers("PUT", path, body)
        self.identifiers("DELETE", path, found=None)
        self.ask("PUT", path.format(foreign), body, status=404)
        self.ask("PUT", path.format(foreign), BROKEN, status=404)
        self.ask("DELETE", path.format(foreign), status=404)
        self.ask("PUT", path.format(1), dict(name=5), status=400)
        self.ask("PUT", path.format(1), body, status=200)
        self.ask("PUT", path.format(1), dict(body, name=" Night "), status=200)
        self.ask("DELETE", path.format(1), status=200)
        self.ask("DELETE", path.format(1), status=404)

    def test_update(self):
        self.policy()
        path = f"{self.root}/escalation-policies/1"
        self.refused(path, "PUT")
        self.assertEqual(self.c.call("GET", f"{self.root}/escalation-policies")["policies"][0]["name"], "Night")


class Contacts(Oncall):
    def test_create(self):
        for body in (BROKEN, dict(methodType=5), dict(EMAIL, enabled="yes"), b"[]", b"",
                     b'{"methodType":"email","config":{"email":}'):
            self.ask("POST", "contact-methods", body, status=400)
        self.ask("POST", "contact-methods", b"null", status=422)
        self.assertEqual(self.c.call("GET", "contact-methods")["methods"], [])

    def test_method(self):
        self.c.call("POST", "contact-methods", EMAIL, status=201)
        token = self.member("user")
        theirs = self.c.call("POST", "contact-methods", dict(EMAIL, config=dict(email="other@example.com")),
                             status=201, token=token)["id"]
        self.identifiers("PUT", "contact-methods/{}", dict(enabled=True))
        self.ask("PUT", f"contact-methods/{theirs}", dict(enabled=False), status=404)
        self.ask("PUT", f"contact-methods/{theirs}", BROKEN, status=404)
        self.ask("PUT", "contact-methods/1", dict(methodType=5), status=400)
        self.ask("PUT", "contact-methods/1", dict(enabled="yes"), status=400)
        for action in ("test", "verify"):
            for key, status in (("abc", 400), ("999", 404), (theirs, 404), (LARGE, 404)):
                self.ask("POST", f"contact-methods/{key}/{action}", dict(code="123456"), status=status)
        self.ask("POST", "contact-methods/abc/verify", BROKEN, status=400)
        self.ask("POST", "contact-methods/999/verify", BROKEN, status=404)
        self.ask("POST", "contact-methods/1/verify", BROKEN, status=400)
        self.ask("POST", "contact-methods/1/verify", dict(code=123456), status=400)
        for key, status in (("abc", 400), ("999", 404), (theirs, 404)):
            self.ask("POST", f"contact-methods/{key}/resend-code", status=status)
        self.identifiers("DELETE", "contact-methods/{}", found=None)
        self.ask("DELETE", f"contact-methods/{theirs}", status=404)
        self.ask("DELETE", "contact-methods/1", status=404, token=token)
        self.ask("DELETE", "contact-methods/1", status=200)
        self.ask("DELETE", "contact-methods/1", status=404)
        self.assertEqual(len(self.c.call("GET", "contact-methods", token=token)["methods"]), 1)

    def test_chains(self):
        self.c.call("POST", "contact-methods", EMAIL, status=201)
        link = dict(contactMethodId=1, delayMinutes=0)
        for body in (BROKEN, dict(high="1"), dict(high=[1]), dict(high=[dict(link, contactMethodId="1")]),
                     dict(low=[dict(link, delayMinutes="0")]), dict(low=[dict(link, delayMinutes=1.5)]), b"[]"):
            self.ask("PUT", "user-notification-rules", body, status=400)
        for body in (dict(high=[link] * 11), dict(low=[link] * 11), dict(high=[link], low=[link] * 11),
                     dict(high=[dict(contactMethodId=99, delayMinutes=500)] * 11),
                     dict(high=[dict(link, delayMinutes=121)]), dict(high=[dict(link, delayMinutes=-1)]),
                     dict(low=[dict(contactMethodId=99, delayMinutes=121)]),
                     dict(high=[dict(link, contactMethodId=99)]), dict(low=[link, dict(delayMinutes=5)])):
            self.ask("PUT", "user-notification-rules", body, status=422)
        self.assertEqual(self.c.call("GET", "user-notification-rules"), dict(high=[], low=[]))
        for body in (dict(high=[link] * 10, low=[dict(link, delayMinutes=120)] * 10), dict(high=None), {}):
            self.ask("PUT", "user-notification-rules", body, status=200)


class Overview(Oncall):
    RANGE = dict(PAGE, fromDate="2026-03-01T00:00:00Z", toDate="2026-03-08T00:00:00Z")
    BACKWARDS = dict(PAGE, fromDate="2026-03-08T00:00:00Z", toDate="2026-03-07T23:59:59.999Z")

    def malformed(self, path):
        for body in (BROKEN, {}, dict(self.RANGE, pagination=None), dict(self.RANGE, pagination=dict(page=0, pageSize=50)),
                     dict(self.RANGE, pagination=dict(page=1, pageSize=101)), dict(self.RANGE, pagination=dict(pageSize=50)),
                     dict(self.RANGE, pagination=dict(page="1", pageSize=50)), dict(self.RANGE, search=5),
                     dict(self.RANGE, fromDate="yesterday"), dict(self.RANGE, fromDate="2026-03-01"),
                     dict(self.RANGE, toDate=SPACED), dict(self.RANGE, toDate="2026-03-08T00:00:00"),
                     dict(self.RANGE, toDate=1772928000), dict(self.RANGE, fromDate=""), b"[]"):
            self.ask("POST", f"{self.root}/overview/{path}", body, status=400)

    def test_issues(self):
        path = f"{self.root}/overview/issues"
        self.malformed("issues")
        for body in (dict(self.RANGE, orderBy=5), dict(self.RANGE, searchType=5)):
            self.ask("POST", path, body, status=400)
        for body in (self.BACKWARDS, dict(self.BACKWARDS, pagination=dict(page=1001, pageSize=1)), dict(PAGE, fromDate=self.RANGE["fromDate"]),
                     dict(self.RANGE, pagination=dict(page=1001, pageSize=1)),
                     dict(self.RANGE, pagination=dict(page=11, pageSize=100)),
                     dict(self.RANGE, pagination=dict(page=21, pageSize=50))):
            self.ask("POST", path, body, status=422)
        for body in (self.RANGE, PAGE, dict(PAGE, toDate=self.RANGE["toDate"]), dict(self.RANGE, fromDate=self.RANGE["toDate"]),
                     dict(self.RANGE, pagination=dict(page=1000, pageSize=1)),
                     dict(self.RANGE, pagination=dict(page=10, pageSize=100)),
                     dict(self.RANGE, fromDate=None, toDate=None), dict(self.RANGE, orderBy="nope", searchType="nope")):
            self.ask("POST", path, body, status=200)

    def test_pages(self):
        path = f"{self.root}/overview/pages"
        self.malformed("pages")
        for body in (dict(self.RANGE, status=5), dict(self.RANGE, status="closed"), dict(self.RANGE, status="Active"),
                     dict(self.BACKWARDS, status="closed")):
            self.ask("POST", path, body, status=400)
        self.ask("POST", path, self.BACKWARDS, status=422)
        self.ask("POST", path, dict(self.BACKWARDS, status="resolved"), status=422)
        for body in (self.RANGE, PAGE, dict(PAGE, fromDate=self.RANGE["toDate"]), dict(PAGE, toDate=self.RANGE["fromDate"]),
                     dict(self.RANGE, fromDate=self.RANGE["toDate"]), dict(self.BACKWARDS, toDate=None),
                     dict(self.RANGE, pagination=dict(page=5000, pageSize=1)),
                     *(dict(self.RANGE, status=status) for status in ("", "active", "open", "acknowledged", "resolved"))):
            self.ask("POST", path, body, status=200)

    def test_incidents(self):
        path = f"{self.root}/overview/incidents"
        self.malformed("incidents")
        self.ask("POST", path, self.BACKWARDS, status=422)
        for body in (self.RANGE, PAGE, dict(PAGE, fromDate=self.RANGE["toDate"]), dict(PAGE, toDate=self.RANGE["fromDate"]),
                     dict(self.RANGE, fromDate=self.RANGE["toDate"]), dict(self.BACKWARDS, fromDate=None),
                     dict(self.RANGE, pagination=dict(page=5000, pageSize=1))):
            self.ask("POST", path, body, status=200)


if __name__ == "__main__":
    unittest.main()
