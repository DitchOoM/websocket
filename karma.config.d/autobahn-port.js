// The Autobahn fuzzingserver's host port is chosen by the container runtime (see
// .github/scripts/start_fuzzingserver.sh); the browser has no environment, so hand it to the
// tests through the karma client config (read as window.__karma__.config.autobahnPort).
config.client = config.client || {}
config.client.autobahnPort = process.env.AUTOBAHN_PORT || '9001'
