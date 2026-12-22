Feature: isaac remote retries fast while the server still holds its stream
  When the socket drops but Isaac stays up, cli-server keeps the command for
  its grace window and advertises that window in start-ack (grace-ms). The
  remote retries every 250 ms for that long, so a reattach lands within 250 ms
  of the link coming back and no turn in progress is lost. After the window
  the stream is gone, and the remote backs off from the start of its schedule.

  Bound in spec/isaac/cli_proxy/grace_retry_steps.clj: a loopback stub whose
  connects are refused for a stretch of a fake clock that the proxy's sleeps
  advance.

  @wip
  Scenario: a 10 s drop under a 30 s grace reattaches within 250 ms of the link coming back
    Given a stub /cli server whose start-ack advertises grace-ms 30000
    When the network between the remote and the stub is down for 10000 ms
    Then the remote waited 250 ms between every attempt
    And the remote reattached to stream "s-1" with no fresh start

  @wip
  Scenario: after the grace window the remote backs off from 250 ms
    Given a stub /cli server whose start-ack advertises grace-ms 3000
    When the network between the remote and the stub is down for 6000 ms
    Then the remote waited 250 ms 12 times, then 250, 500, 1000, 2000 ms
    And the remote reattached to stream "s-1" with no fresh start

  @wip
  Scenario: a server that advertises no grace gets fast retries for its old 2 s window
    Given a stub /cli server whose start-ack advertises no grace
    When the network between the remote and the stub is down for 3500 ms
    Then the remote waited 250 ms 8 times, then 250, 500, 1000 ms
    And the remote reattached to stream "s-1" with no fresh start

  @wip
  Scenario: a fresh start's grace window replaces the old one
    Given a stub /cli server whose start-ack advertises grace-ms 1000
    When the network is down for 1500 ms, the stub forgets the stream and its fresh start-ack advertises grace-ms 5000, then the network is down for 6000 ms
    Then the remote waited 250 ms 4 times, then 250, 500 ms; then 250 ms 20 times, then 250, 500, 1000 ms
    And the remote started fresh once, then reattached to stream "s-1"

  @wip
  Scenario: a long outage logs the first attempt, then one reconnecting line every 2 s, then a summary
    A 250 ms fast retry against a server that is down would print four lines a
    second; a client watching stderr would churn on each.
    Given a stub /cli server whose start-ack advertises grace-ms 30000
    When the network between the remote and the stub is down for 13000 ms
    Then the remote logged reconnecting for attempts 1, 9, 17, 25, 33, 41, 49
    And the remote printed the status line "reconnected after 53 attempts in 13.0 s"
    And the remote reattached to stream "s-1" with no fresh start

  @wip
  Scenario: giving up says how many attempts were made
    Given the env var "ISAAC_REMOTE_RECONNECT_SECS" is set to "5"
    And a stub /cli server whose start-ack advertises grace-ms 30000
    When the network between the remote and the stub is down for 60000 ms
    Then the remote logged reconnecting for attempts 1, 9, 17
    And the remote printed the status line "could not reconnect within 5s (20 attempts)"

  @wip
  Scenario: an attach-ack's grace-ms replaces the retry window for the next drop
    cli-server reads grace-ms from live config at every reattach, so a
    hot-reloaded value reaches a remote that is already running.
    Given a stub /cli server whose start-ack advertises grace-ms 1000
    When the network is down for 500 ms, the stub's attach-ack advertises grace-ms 5000, then the network is down for 6000 ms
    Then the remote waited 250 ms 22 times, then 250, 500, 1000 ms

  @wip
  Scenario: COMPAT an attach-ack without grace-ms keeps the window the remote has
    A cli-server that predates grace-ms in attach-ack.
    Given a stub /cli server whose start-ack advertises grace-ms 1000
    When the network is down for 500 ms, the stub's attach-ack advertises no grace, then the network is down for 3000 ms
    Then the remote waited 250 ms 6 times, then 250, 500, 1000, 2000 ms
