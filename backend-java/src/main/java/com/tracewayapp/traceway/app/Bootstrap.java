package com.tracewayapp.traceway.app;

import com.tracewayapp.traceway.accounts.AccountHooks;
import com.tracewayapp.traceway.accounts.Models.Organization;
import com.tracewayapp.traceway.accounts.Models.User;
import com.tracewayapp.traceway.accounts.OrganizationRepository;
import com.tracewayapp.traceway.accounts.UserRepository;
import com.tracewayapp.traceway.auth.Passwords;
import com.tracewayapp.traceway.config.Log;
import com.tracewayapp.traceway.db.Db;
import com.tracewayapp.traceway.http.binding.Binder;
import com.tracewayapp.traceway.projects.Project;
import com.tracewayapp.traceway.projects.ProjectHooks;
import com.tracewayapp.traceway.projects.ProjectRepository;
import com.tracewayapp.traceway.projects.ProjectValidation;
import com.tracewayapp.traceway.util.GoTime;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jdbi.v3.core.Handle;
import org.snakeyaml.engine.v2.api.Load;
import org.snakeyaml.engine.v2.api.LoadSettings;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * {@code cmd/bootstrap.go}: BOOTSTRAP_FILE creates the organization, users and projects (with operator-chosen
 * tokens) on the first start, while the main database is still empty. A broken file stops startup.
 */
@Singleton
public final class Bootstrap {
    static final long ADVISORY_LOCK = 824737010;
    static final int MAX_FILE_BYTES = 1 << 20;
    static final Pattern TOKEN = Pattern.compile("^[A-Za-z0-9._~-]{16,64}$");
    static final Pattern BCRYPT = Pattern.compile("^\\$2[aby]\\$\\d\\d\\$[./A-Za-z0-9]{53}$");
    static final int MAX_USER_FIELD = 255;

    private final OrganizationRepository organizationRepository;
    private final UserRepository userRepository;
    private final AccountHooks accountHooks;
    private final ProjectRepository projectRepository;
    private final Db db;
    private final ProjectHooks projectHooks;

    @Inject
    Bootstrap(OrganizationRepository organizationRepository, UserRepository userRepository, AccountHooks accountHooks,
            ProjectRepository projectRepository, Db db, ProjectHooks projectHooks) {
        this.organizationRepository = organizationRepository;
        this.userRepository = userRepository;
        this.accountHooks = accountHooks;
        this.projectRepository = projectRepository;
        this.db = db;
        this.projectHooks = projectHooks;
    }

    record Org(String name, String timezone) {}

    record BUser(String email, String name, String role, String password, String passwordHash) {}

    record BProject(String name, String framework, String token, String sourceMapToken) {}

    record File(Org organization, List<BUser> users, List<BProject> projects) {}

    static final class FileError extends Exception {
        FileError(String message) {
            super(message);
        }
    }

    public void run(String path) {
        if (path == null || path.isEmpty()) {
            return;
        }
        try {
            apply(path);
        } catch (FileError e) {
            System.err.println("FATAL: cannot use bootstrap file " + path + ":\n  " + e.getMessage().replace("\n", "\n  "));
            System.err.println("Nothing was created. Fix the file and start Traceway again.");
            System.exit(1);
        } catch (Exception e) {
            throw new IllegalStateException("applying bootstrap file " + path + " failed: " + e.getMessage(), e);
        }
    }

    boolean fresh(Handle tx) {
        return !organizationRepository.hasOrganizations(tx) && !userRepository.hasUsers(tx);
    }

    void apply(String path) throws Exception {
        if (!db.transaction(this::fresh)) {
            Log.logf("Bootstrap: %s was not applied, the database already has an organization or a user", path);
            return;
        }
        File file = load(path);
        List<String> hashes = new ArrayList<>();
        for (BUser u : file.users()) {
            hashes.add(u.passwordHash().isEmpty() ? Passwords.hash(u.password()) : u.passwordHash());
        }
        boolean[] applied = {false};
        List<Project> generated = db.transaction(tx -> {
            if (!db.isSqlite()) {
                tx.execute("SELECT pg_advisory_xact_lock(" + ADVISORY_LOCK + ")");
            }
            if (!fresh(tx)) {
                return List.<Project>of();
            }
            applied[0] = true;
            return write(tx, file, hashes);
        });
        if (!applied[0]) {
            Log.logf("Bootstrap: %s was not applied, another instance starting at the same time applied it", path);
            return;
        }
        for (Project p : generated) {
            Log.local("Bootstrap: project \"%s\" was given the token %s", p.name(), p.token());
        }
        Log.logf("Bootstrap: created organization \"%s\" with %d users and %d projects from %s",
                file.organization().name(), file.users().size(), file.projects().size(), path);
    }

    List<Project> write(Handle tx, File f, List<String> hashes) throws Exception {
        Organization org = organizationRepository.create(tx, f.organization().name(), f.organization().timezone());
        User owner = null;
        for (int i = 0; i < f.users().size(); i++) {
            BUser u = f.users().get(i);
            User user = userRepository.create(tx, u.email(), u.name(), hashes.get(i));
            organizationRepository.addUser(tx, org.id(), user.id(), u.role());
            if (owner == null && u.role().equals("owner")) {
                owner = user;
            }
        }
        accountHooks.runPostRegistrationWithoutRequest(tx, org, owner);
        List<Project> generated = new ArrayList<>();
        for (BProject p : f.projects()) {
            Project project = projectRepository.createWithOrganizationAndTokens(tx, p.name(), p.framework(), org.id(),
                    p.token(), p.sourceMapToken());
            projectHooks.populateDashboards(tx, project, owner.id());
            if (p.token().isEmpty()) {
                generated.add(project);
            }
        }
        return generated;
    }

    static File load(String path) throws FileError {
        byte[] data;
        try {
            data = Files.readAllBytes(Path.of(path));
        } catch (Exception e) {
            throw new FileError("open " + path + ": no such file or directory");
        }
        if (data.length > MAX_FILE_BYTES) {
            throw new FileError("the file is larger than 1 MB");
        }
        return parse(new String(data, StandardCharsets.UTF_8));
    }

    static File parse(String text) throws FileError {
        List<Object> docs = new ArrayList<>();
        try {
            Iterator<Object> it = new Load(LoadSettings.builder().setAllowDuplicateKeys(true).build()).loadAllFromString(text).iterator();
            while (it.hasNext()) {
                docs.add(it.next());
            }
        } catch (RuntimeException e) {
            throw new FileError("yaml: " + firstLine(e.getMessage()));
        }
        if (docs.isEmpty() || (docs.size() == 1 && docs.getFirst() == null)) {
            throw new FileError("the file is empty");
        }
        if (docs.size() > 1) {
            throw new FileError("the file holds more than one YAML document (a line with ---), only one is read");
        }
        Map<String, Object> root = mapping(docs.getFirst(), "");
        List<String> unknown = new ArrayList<>();
        known(root, Set.of("organization", "users", "projects"), "", unknown);
        Map<String, Object> o = root.get("organization") == null ? Map.of() : mapping(root.get("organization"), "organization");
        known(o, Set.of("name", "timezone"), "organization.", unknown);
        List<BUser> users = new ArrayList<>();
        for (Object x : list(root.get("users"), "users")) {
            Map<String, Object> m = mapping(x, "users");
            known(m, Set.of("email", "name", "role", "password", "passwordHash"), "", unknown);
            users.add(new BUser(str(m, "email"), str(m, "name"), str(m, "role"), str(m, "password"), str(m, "passwordHash")));
        }
        List<BProject> projects = new ArrayList<>();
        for (Object x : list(root.get("projects"), "projects")) {
            Map<String, Object> m = mapping(x, "projects");
            known(m, Set.of("name", "framework", "token", "sourceMapToken"), "", unknown);
            projects.add(new BProject(str(m, "name"), str(m, "framework"), str(m, "token"), str(m, "sourceMapToken")));
        }
        if (!unknown.isEmpty()) {
            throw new FileError("yaml: unmarshal errors:\n  " + String.join("\n  ", unknown));
        }
        return validate(new File(new Org(str(o, "name"), str(o, "timezone")), users, projects));
    }

    private static String firstLine(String s) {
        if (s == null) {
            return "invalid YAML";
        }
        int nl = s.indexOf('\n');
        return nl < 0 ? s : s.substring(0, nl);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapping(Object o, String at) throws FileError {
        if (o instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        throw new FileError("yaml: unmarshal errors:\n  " + (at.isEmpty() ? "" : at + ": ") + "expected a mapping, found " + kind(o));
    }

    private static List<?> list(Object o, String at) throws FileError {
        if (o == null) {
            return List.of();
        }
        if (o instanceof List<?> l) {
            return l;
        }
        throw new FileError("yaml: unmarshal errors:\n  " + at + ": expected a list, found " + kind(o));
    }

    private static String kind(Object o) {
        return o instanceof Map ? "a mapping" : o instanceof List ? "a list" : "a single value";
    }

    private static void known(Map<String, Object> m, Set<String> fields, String prefix, List<String> unknown) {
        for (String k : m.keySet()) {
            if (!fields.contains(k)) {
                unknown.add("field " + k + " not found");
            }
        }
    }

    private static String str(Map<String, Object> m, String key) throws FileError {
        Object v = m.get(key);
        if (v == null) {
            return "";
        }
        if (v instanceof Map || v instanceof List) {
            throw new FileError("yaml: unmarshal errors:\n  expected a single value, found " + kind(v));
        }
        return String.valueOf(v);
    }

    static File validate(File f) throws FileError {
        List<String> problems = new ArrayList<>();
        String orgName = f.organization().name().strip();
        int n = orgName.codePointCount(0, orgName.length());
        if (n < 1 || n > 100) {
            problems.add("organization.name: must be between 1 and 100 characters");
        }
        String tz = f.organization().timezone().strip();
        if (tz.isEmpty()) {
            tz = "UTC";
        }
        String tzProblem = GoTime.timezoneProblem(tz);
        if (tzProblem != null) {
            problems.add("organization.timezone: " + tzProblem);
        }
        if (f.users().isEmpty()) {
            problems.add("users: at least one user is required");
        }
        Map<String, Integer> emails = new HashMap<>();
        int owners = 0;
        List<BUser> users = new ArrayList<>();
        for (int i = 0; i < f.users().size(); i++) {
            BUser u = f.users().get(i);
            String at = "users[" + i + "]";
            String email = u.email().strip();
            if (email.isEmpty() || !Binder.isEmail(email)) {
                problems.add(at + ".email: \"" + email + "\" is not an email address of the form name@domain.tld");
            } else if (email.codePointCount(0, email.length()) > MAX_USER_FIELD) {
                problems.add(at + ".email: must be at most " + MAX_USER_FIELD + " characters");
            } else if (emails.containsKey(email.toLowerCase())) {
                problems.add(at + ".email: " + email + " is already used by users[" + emails.get(email.toLowerCase()) + "]");
            } else {
                emails.put(email.toLowerCase(), i);
            }
            String name = u.name().strip();
            if (name.isEmpty()) {
                int a = email.indexOf('@');
                name = a < 0 ? email : email.substring(0, a);
            }
            if (name.codePointCount(0, name.length()) > MAX_USER_FIELD) {
                problems.add(at + ".name: must be at most " + MAX_USER_FIELD + " characters");
            }
            switch (u.role()) {
                case "owner" -> owners++;
                case "admin", "user", "readonly" -> { }
                default -> problems.add(at + ".role: must be owner, admin, user or readonly");
            }
            if (!u.password().isEmpty() && !u.passwordHash().isEmpty()) {
                problems.add(at + ": set password or passwordHash, not both");
            } else if (!u.passwordHash().isEmpty()) {
                if (!BCRYPT.matcher(u.passwordHash()).matches()) {
                    problems.add(at + ".passwordHash: is not a complete bcrypt hash ($2a$, $2b$ or $2y$ followed by the cost and 53 characters)");
                }
            } else if (u.password().isEmpty()) {
                problems.add(at + ": password or passwordHash is required");
            } else if (u.password().getBytes(StandardCharsets.UTF_8).length < 8) {
                problems.add(at + ".password: must be at least 8 characters");
            } else if (u.password().getBytes(StandardCharsets.UTF_8).length > 72) {
                problems.add(at + ".password: must be at most 72 bytes");
            }
            users.add(new BUser(email, name, u.role(), u.password(), u.passwordHash()));
        }
        if (!f.users().isEmpty() && owners == 0) {
            problems.add("users: at least one user needs the role owner");
        }
        Map<String, Integer> names = new HashMap<>();
        Map<String, String> tokens = new HashMap<>();
        List<BProject> projects = new ArrayList<>();
        for (int i = 0; i < f.projects().size(); i++) {
            BProject p = f.projects().get(i);
            String at = "projects[" + i + "]";
            String name = p.name().strip();
            String framework = p.framework().isEmpty() ? "opentelemetry" : p.framework();
            String msg = ProjectValidation.validateNew(name, framework);
            if (!msg.isEmpty()) {
                problems.add(at + ": " + msg);
            } else if (names.containsKey(name.toLowerCase())) {
                problems.add(at + ".name: \"" + name + "\" is already used by projects[" + names.get(name.toLowerCase()) + "]");
            } else {
                names.put(name.toLowerCase(), i);
            }
            for (String[] t : new String[][] {{"token", p.token()}, {"sourceMapToken", p.sourceMapToken()}}) {
                if (t[1].isEmpty()) {
                    continue;
                }
                if (!TOKEN.matcher(t[1]).matches()) {
                    problems.add(at + "." + t[0] + ": must be 16 to 64 characters of letters, digits, '.', '_', '~' and '-'");
                } else if (tokens.containsKey(t[1])) {
                    problems.add(at + "." + t[0] + ": is the same as " + tokens.get(t[1]));
                } else {
                    tokens.put(t[1], at + "." + t[0]);
                }
            }
            projects.add(new BProject(name, framework, p.token(), p.sourceMapToken()));
        }
        if (!problems.isEmpty()) {
            throw new FileError(String.join("\n", problems));
        }
        return new File(new Org(orgName, tz), users, projects);
    }
}
