# TIET-Sync — Thapar Academic OS (Full-Stack)

A university consultation scheduler, classroom locator, and academic workstation platform built for **Thapar Institute of Engineering & Technology (TIET)**. The platform features three distinct user roles (**Student**, **Professor**, and **Admin**) and is backed by a Java 21 and Spring Boot server with SQLite or PostgreSQL.

---

## 🚀 Tech Stack

- **Frontend**: React 18, React Router v6, Tailwind CSS, Lucide Icons, Vite
- **Backend**: Java 21, Spring Boot, Maven
- **Database**: JDBC with SQLite for local development and PostgreSQL for deployments
- **Auth & Security**: JWT (Bearer tokens & `httpOnly` cookies), bcrypt password hashing, security headers, CORS, rate limiting
- **File Uploads & Storage**: Local disk, Amazon S3 or Google Cloud Storage, with 10 MiB per file and a 20 MiB workspace quota per user

---

## 📋 Table of Contents
1. [Quick Start & Setup](#-quick-start--setup)
2. [Environment Variables](#-environment-variables)
3. [Database Migrations & Seeding](#-database-migrations--seeding)
4. [Demo Credentials](#-demo-credentials)
5. [Complete API Endpoints Reference](#-complete-api-endpoints-reference)
6. [Business Rules Enforced on Server](#-business-rules-enforced-on-server)
7. [Verification & Testing Checklist](#-verification--testing-checklist)

---

## 🛠️ Quick Start & Setup

Install JDK 21, Maven 3.9 or newer, and Node.js 24 or newer. Run these commands from the project root to initialize a fresh demo database and start both servers.

```bash
npm ci
cp .env.example .env
npm run setup
npm run dev
```

Open the original application at [http://localhost:3000](http://localhost:3000), the Java API at [http://localhost:5050](http://localhost:5050), or its API documentation at [http://localhost:5050/docs](http://localhost:5050/docs).

Use `npm run server` and `npm run client` to run them in separate terminals. Build the executable backend with `mvn package` and start it from the project root with `java -jar target/tiet-sync-1.0.0.jar`.

---

## ⚙️ Environment Variables

Create `.env` in the project root. Environment variables override values in this file.

| Variable | Description | Default / Example |
| :--- | :--- | :--- |
| `DATABASE_URL` | SQLite file path or PostgreSQL connection URI | `"file:./dev.db"` |
| `JWT_SECRET` | Secret key used for signing and verifying JWT tokens | `"tiet_sync_dev_only_secret_change_me"` |
| `CLIENT_URL` | Frontend origin for CORS policy | `"http://localhost:3000"` |
| `PORT` | Port for the Java backend server | `5050` |
| `MAX_USER_STORAGE_BYTES` | Maximum file storage quota per user in bytes (20 MB) | `20971520` |

---

## 🗄️ Database Migrations & Seeding

The Java backend uses the original table and column names. Its SQLite and PostgreSQL schemas are in `backend/src/main/resources/`. The Prisma schema supplies the fixture client used by the integration tests.

### Key database tables
- `User`: Base account model with roles `STUDENT`, `PROFESSOR`, `ADMIN` and status `ACTIVE`, `INACTIVE`
- `StudentProfile`: Roll number, branch, academic year
- `ProfessorProfile`: Teacher code, department relation, designation, office location, office hours
- `Department`: Academic departments (CSED, Physics, Mathematics, Electronics, Mechanical, etc.)
- `Classroom`: Lecture halls and computing labs with capacity, block, floor, and amenities
- `TimetableEntry`: Academic weekly periods (0-12) for student or faculty schedule
- `OfficeHour` & `BlockedDate`: Professor consultation availability configuration
- `MeetingRequest`: Full lifecycle requests (`PENDING`, `ACCEPTED`, `REJECTED`, `CANCELLED`, `RESCHEDULE_PROPOSED`)
- `Task`, `Note`, `Link`, `FileUpload`: User workspace workstation resources
- `Notification` & `AuditLog`: Automatic notification dispatch and system-wide audit trail

### Migrate and seed

For an existing database, set `DATABASE_URL` and run the migration. The default SQLite URL, `file:./dev.db`, resolves to `prisma/dev.db`, the original development path.

```bash
npm run build:backend
npm run migrate:deploy
```

`npm run seed:demo` replaces the configured development database with the original demo records. `npm run seed:prod` applies the schema and initializes the production administrator and core departments from the deployment configuration. See the [deployment guide](DEPLOYMENT.md) for PostgreSQL and cloud storage settings.

---

## 🔑 Demo Credentials

All demo accounts use the standard password: `demo123`

| Role | Email | Password | Description |
| :--- | :--- | :--- | :--- |
| **Student** | `student@demo.com` | `demo123` | Sumit Bansal (Roll: 102303492, CSE 3rd Year) |
| **Professor** | `professor@demo.com` | `demo123` | Dr. Rajesh Kumar (CSED, Associate Professor, Cabin C-314) |
| **Admin** | `admin@demo.com` | `demo123` | Dean Academic Administration |

*Additional Seeded Accounts:*
- Students include `pnarang_be23@thapar.edu` and `akash.verma@thapar.edu`.
- Faculty include `sbansal@thapar.edu`, `hsingh@thapar.edu`, `msharma@thapar.edu`, `rgupta@thapar.edu` and `akaur@thapar.edu`.

---

## 📡 Complete API Endpoints Reference

All endpoints are prefixed with `/api`.

### 1. Authentication (`/api/auth`)
| Method | Endpoint | Access | Description |
| :--- | :--- | :--- | :--- |
| `POST` | `/auth/register` | Public | Register new student or professor (institutional email required) |
| `POST` | `/auth/login` | Public | Authenticate user, set `httpOnly` cookie and return Bearer token |
| `POST` | `/auth/logout` | Authenticated | Clears auth session and cookie |
| `GET` | `/auth/me` | Authenticated | Fetch current user session profile |
| `PATCH` | `/auth/change-password` | Authenticated | Change account password (validates old password) |

### 2. Professors Directory & Profile (`/api/professors`)
| Method | Endpoint | Access | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/professors` | Public / Auth | Search by name or code, filter by department, sort `az` or `dept` |
| `GET` | `/professors/:id` | Public / Auth | Get complete professor profile with office hours & bio |
| `PATCH` | `/professors/me` | Professor | Professor updates their own profile details |

### 3. Classrooms Directory (`/api/classrooms`)
| Method | Endpoint | Access | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/classrooms` | Public / Auth | Search by room name/code, filter by block and room type |
| `GET` | `/classrooms/:id` | Public / Auth | Get classroom details, capacity, and amenities |

### 4. Timetable & Availability Engine (`/api/timetable`)
| Method | Endpoint | Access | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/timetable/me` | Authenticated | Get current user's weekly timetable entries |
| `PUT` | `/timetable/me/cell` | Authenticated | Upsert a single class block (day 0-6, period 0-12) |
| `DELETE` | `/timetable/me/cell/:id` | Authenticated | Delete a specific timetable period cell |
| `POST` | `/timetable/me/import` | Authenticated | Batch import timetable periods via CSV or JSON array |
| `GET` | `/timetable/professors/:id/timetable` | Authenticated | Public timetable for a professor |
| `GET` | `/timetable/professors/:id/availability` | Authenticated | **Dynamic Slot Availability**: computes free/busy slots based on classes, office hours, accepted meetings, and blocked dates |
| `POST` | `/timetable/office-hours` | Professor | Configure professor recurring office hours |
| `DELETE`| `/timetable/office-hours/:id` | Professor | Delete configured office hour slot |
| `POST` | `/timetable/blocked-dates` | Professor | Block dates for conferences, leaves, or academic duties |
| `DELETE`| `/timetable/blocked-dates/:id` | Professor | Remove a blocked date |

### 5. Meeting Requests (`/api/requests`)
| Method | Endpoint | Access | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/requests` | Authenticated | List requests with filters (`userId`, `role`, `status`) |
| `GET` | `/requests/mine` | Student | List logged-in student's own requests |
| `GET` | `/requests/incoming` | Professor | List requests addressed to logged-in professor |
| `POST` | `/requests` | Student | Submit meeting request with conflict check and optional file upload |
| `PATCH` | `/requests/:id/accept` | Professor | **Accept request (locks slot with transactional double-booking prevention)** |
| `PATCH` | `/requests/:id/reject` | Professor | Reject request with mandatory or optional professor remark |
| `PATCH` | `/requests/:id/suggest-time` | Professor | Propose alternative date and slot |
| `PATCH` | `/requests/:id/respond-reschedule` | Student | Student accepts or declines proposed rescheduled time |
| `PATCH` | `/requests/:id/reschedule` | Student | Student updates time while request is still pending |
| `PATCH` | `/requests/:id/cancel` | Student/Admin | Cancel meeting request |
| `GET` | `/requests/:id/attachment` | Participants/Admin | Securely download uploaded project synopsis or attachment |

### 6. Workspace Workstation (`/api/workspace`)
| Method | Endpoint | Access | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/workspace/:ownerId` | Authenticated | Get tasks, notes, links, files, and 20 MB storage meter info |
| `GET` | `/workspace/storage-used` | Authenticated | Get authenticated user storage consumption breakdown |
| `POST` | `/workspace/:ownerId/tasks` | Authenticated | Create coursework task |
| `PATCH` | `/workspace/tasks/:id` | Authenticated | Toggle task completion (`done`) or update label |
| `DELETE`| `/workspace/tasks/:id` | Authenticated | Delete task |
| `POST` | `/workspace/:ownerId/notes` | Authenticated | Create academic note |
| `PATCH` | `/workspace/notes/:id` | Authenticated | Update note title and content |
| `DELETE`| `/workspace/notes/:id` | Authenticated | Delete note |
| `POST` | `/workspace/:ownerId/links` | Authenticated | Save academic resource URL link |
| `DELETE`| `/workspace/links/:id` | Authenticated | Remove link |
| `POST` | `/workspace/:ownerId/files` | Authenticated | **Upload file with 20 MB cumulative quota validation** |
| `DELETE`| `/workspace/files/:id` | Authenticated | Delete file and reclaim storage quota |

### 7. Notifications & Audit Logs
| Method | Endpoint | Access | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/notifications/:userId` | Authenticated | Get notifications for user |
| `PATCH` | `/notifications/:id/read` | Authenticated | Mark notification as read |
| `POST` | `/notifications/:userId/read-all`| Authenticated | Mark all notifications read |
| `GET` | `/admin/audit-logs` | Admin | Chronological log of meeting transitions & admin actions |

### 8. Dashboards (`/api/dashboard`)
| Method | Endpoint | Access | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/dashboard/student` | Student | Aggregated next class, today's schedule, pending tasks, recent activity |
| `GET` | `/dashboard/professor` | Professor | Aggregated today's lectures, confirmed consultations, pending requests |
| `GET` | `/dashboard/admin` | Admin | University-wide counts of students, faculty, rooms, and request status metrics |

### 9. Admin Operations (`/api/admin`)
| Method | Endpoint | Access | Description |
| :--- | :--- | :--- | :--- |
| `GET` | `/admin/students` | Admin | List all registered students |
| `POST` | `/admin/students` | Admin | Add student record |
| `DELETE`| `/admin/students/:id` | Admin | Delete student record |
| `POST` | `/admin/students/import` | Admin | Batch import students via CSV |
| `POST` | `/admin/students/:id/reset-password` | Admin | Reset student password |
| `GET` | `/admin/professors` | Admin | List all faculty profiles |
| `POST` | `/admin/professors` | Admin | Add new faculty profile |
| `PUT` | `/admin/professors/:id` | Admin | Update faculty profile details |
| `DELETE`| `/admin/professors/:id` | Admin | **Soft-deletes (INACTIVE) if professor has request history; hard-deletes otherwise** |
| `POST` | `/admin/classrooms` | Admin | Add new classroom or lab |
| `DELETE`| `/admin/classrooms/:id` | Admin | Delete classroom |
| `GET` | `/admin/departments` | Admin | List academic departments |
| `POST` | `/admin/departments` | Admin | Create department |
| `DELETE`| `/admin/departments/:id` | Admin | Delete department |
| `GET` | `/admin/requests` | Admin | Master consultation log across all users |
| `POST` | `/admin/requests/:id/override-cancel` | Admin | Administrative override to cancel any request |
| `GET` | `/admin/timetables/:userId` | Admin | Inspect any user's weekly timetable |

---

## 🛡️ Business Rules Enforced on Server

1. **Transactional Double-Booking Prevention**: A consultation slot can have only one `ACCEPTED` meeting for a professor. Acceptance runs within a database transaction that checks for existing confirmed bookings and atomically updates the request.
2. **Conflict Validation Engine**:
   - Booking dates must be in the future (past dates rejected with 409).
   - Slot must not conflict with professor's scheduled classes.
   - Slot must not fall on professor's blocked dates.
   - Slot must not conflict with an already accepted meeting.
   - Slot must not conflict with the student's own scheduled classes.
3. **Role & Ownership Authorization**:
   - Only the student who created a request can reschedule or cancel it.
   - Only the addressed professor (or Admin) can accept, reject, or propose alternative times.
   - Students cannot access `/api/admin/*` endpoints.
4. **Lifecycle State Machine**: Valid transitions strictly enforced:
   - `PENDING` → `ACCEPTED` / `REJECTED` / `CANCELLED` / `RESCHEDULE_PROPOSED`
   - `RESCHEDULE_PROPOSED` → `PENDING` / `CANCELLED`
5. **Storage Quota (20 MB)**: Cumulative file size per user is checked on every upload. If an upload would push the user's storage above 20 MB, it is blocked with 400 Bad Request.
6. **Professor Deletion Policy**:
   - If a professor has any consultation request history, deleting them performs a **soft-delete** (status `INACTIVE`), canceling any pending requests and notifying affected students.
   - If a professor has no consultation history, they are **hard-deleted**.
7. **Privacy & Security**:
   - Student timetables are private to the student and admins; professor timetables are visible to all authenticated users.
   - `passwordHash` is stripped from all user responses.
   - Attachments can only be downloaded by the student, the professor, or an admin.

---

## Verification and testing

The [test execution report](docs/testing/TEST_REPORT.md) records the upstream test baseline. Run the commands below to produce verification results for the Java port. The [test case catalog](docs/testing/TEST_CASES.md) links named regression cases to those results.

---

## How to run the tests

Use JDK 21, Maven and Node.js 24 or newer. Install the lockfile dependencies and Chromium once per workstation.

```bash
npm ci
npm exec playwright install -- chromium
```

| Command | Runs |
| --- | --- |
| `npm test` | Backend unit, integration, API and frontend component tests |
| `npm run test:unit` | Java unit tests through JUnit |
| `npm run test:api` | Integration and API cases through Supertest |
| `npm run test:frontend` | React Testing Library cases with MSW |
| `npm run test:e2e` | Nine browser scenarios and four axe scans |
| `npm run test:coverage` | Functional tests with JaCoCo and frontend coverage reports |
| `npm run test:load` | 30-second local autocannon benchmark |
| `npm run lint` and `npm run typecheck` | Static checks |

The suites start isolated fixtures automatically. The browser run uses localhost ports 13000 and 15050, and Supertest opens ephemeral ports. No app servers, database seed commands, or development credentials are needed. Reports appear in `coverage/{backend,frontend}/`, `playwright-report/`, and `test-results/`. See the [test plan](docs/testing/TEST_PLAN.md).

To regenerate the course report after coverage, browser, and load runs, collect the requested advisory audit and run the report generator. The audit exits nonzero when it finds advisories.

```bash
npm audit --json > test-results/npm-audit.json
npm run test:report
```
