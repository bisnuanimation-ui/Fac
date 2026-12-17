# Security Specification — local downloader

## 1. Data Invariants
1. **PII Isolation**: `phoneSignups/{signupId}` holds user phone numbers (`fullPhone`, `nationalNumber`). Non-admins MUST NEVER read, list, update, or delete any document in `phoneSignups`.
2. **Write-Once Sign-Up Integrity**: A user signing up can only `create` a valid `PhoneSignup` matching all strict schema types, size bounds, regexes, and `createdAt == request.time`, with zero extra shadow fields (`hasOnly`).
3. **Immutable History & Identity**: `createdAt` cannot be forged or altered after creation; `/admins/{adminId}` cannot be written from client SDKs (prevents self-assigned admin escalation).
4. **Verified Admin Only**: `isAdmin()` verifies either `request.auth.token.email == 'bisnuanimation@gmail.com' && request.auth.token.email_verified == true` OR `exists(/databases/$(database)/documents/admins/$(request.auth.uid))`. Unverified email claims are always rejected.

## 2. The "Dirty Dozen" Attack Payloads (Expected: PERMISSION_DENIED)
1. **Blanket List Scrape**: Non-admin executes `getDocs(collection(db, 'phoneSignups'))` -> DENIED (`allow list: if isAdmin()`).
2. **Single PII Read**: Non-admin executes `getDoc(doc(db, 'phoneSignups', 'any'))` -> DENIED (`allow get: if isAdmin()`).
3. **Ghost Shadow Field**: User creates `phoneSignups/s1` with `{ ..., isAdmin: true }` -> DENIED (`hasOnly` rejects unknown field).
4. **Forged Timestamp**: User creates `phoneSignups/s2` with `createdAt: "2020-01-01"` instead of server `request.time` -> DENIED.
5. **1MB ID Poisoning**: User creates `phoneSignups/${'a'.repeat(500)}` -> DENIED (`isValidId` caps ID length `<= 128`).
6. **Script Injection / Bad Phone Format**: User submits `fullPhone: "<script>alert(1)</script>"` -> DENIED (`matches('^\\+[0-9]{5,20}$')`).
7. **Invalid Country Code**: User submits `countryCode: "bd12"` -> DENIED (`matches('^[A-Z]{2,3}$')`).
8. **Oversized `countryName`**: User submits `countryName: 'X'.repeat(500)` -> DENIED (`size() <= 80`).
9. **Unauthorized Platform Enum**: User submits `platform: "hacked"` -> DENIED (`platform in ['web', 'android']`).
10. **Non-Admin Delete Attempt**: Signed-in non-admin runs `deleteDoc(doc(db, 'phoneSignups', 's1'))` -> DENIED (`isAdmin()`).
11. **Self-Assigned Admin Escalation**: Signed-in user writes `admins/${uid}` `{ role: 'admin' }` -> DENIED (`allow create: if false`).
12. **Unverified Admin Email Spoof**: User signs in with `email: 'bisnuanimation@gmail.com'`, `email_verified: false` -> DENIED (`email_verified == true`).
