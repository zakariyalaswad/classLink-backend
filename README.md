# ClassLink Backend (Spring Boot)

Spring Boot 3.4 REST API for ClassLink, secured with Firebase Authentication (**Google Sign-In only**) and backed by Firebase Realtime Database.

## Authentication & Security
- Clients authenticate exclusively with Google via Firebase Authentication (`google.com` sign-in provider).
- Every `/api/**` request requires a valid Firebase ID token whose `firebase.sign_in_provider` claim equals `google.com`.
- User UID and email are extracted strictly from the verified JWT.

## Notifications
- ClassLink uses in-app notifications persisted in Firebase Realtime Database (`NotificationService`, `/api/notifications`) with per-user, per-type preferences (`dansApplication`) and per-class mute settings.

## Environment Variables (Render / Production)
- `PORT` (default `8081`)
- `FIREBASE_PROJECT_ID` (default `claink-b3eb5`)
- `FIREBASE_DATABASE_URL` (default `https://claink-b3eb5-default-rtdb.firebaseio.com`)
- `FIREBASE_DATABASE_SECRET` (required in production; keep secret)
- `CORS_ALLOWED_ORIGINS` (comma-separated allowed frontend origins)
- `APP_TIMEZONE` (default `Europe/Paris`)
- `CLOUDINARY_CLOUD_NAME` (default `kikly524`)
- `CLOUDINARY_API_KEY`
- `CLOUDINARY_API_SECRET`

## Run & Test
- Run locally: `./mvnw spring-boot:run`
- Run tests: `./mvnw test`
