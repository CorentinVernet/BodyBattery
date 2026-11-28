# Security policy

## Reporting a vulnerability

Please use GitHub's **Private vulnerability reporting** for this repository:
open the **Security** tab, then **Advisories** → **Report a vulnerability**. That
channel is private between you and the maintainers; do not open a public issue
for a security problem.

Include what you can:

- the affected component (phone app, watch app, or `core`),
- the Android and Wear OS versions,
- the steps to reproduce and the impact.

Do not attach real health data, device identifiers, Bluetooth addresses, logs or
screenshots from your own devices; redact them first.

## Scope

The attack surface is the Bluetooth RFCOMM link between the watch and the phone.
The phone listens with the secure RFCOMM variant, accepts only a bonded peer,
pins the first watch that sends a valid reading, bounds the length of a line and
validates every field. Both apps are offline: their manifests declare no
`INTERNET` permission.

Reports about the estimates themselves (a percentage that looks wrong) are not
security issues; please open a regular issue instead.

## Supported versions

The project is developed on the `main` branch and fixes land there. There is no
long-term support branch yet.

## Disclosure

Please give the maintainers time to fix and release before publishing details.
Credit is given in the advisory unless you ask otherwise.