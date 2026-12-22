Feature: an acp remote keeps every prompt across a server restart
  `isaac remote <url> -- acp` stays up while the server restarts. ACP clients
  keep writing JSON-RPC lines the whole time. A line written while the proxy
  is reconnecting goes to the server that comes back, the stdin pump outlives
  a failed send, and a prompt the server never answered is reported as an
  error, never as a finished turn.

  Every scenario is bound (spec/isaac/cli_proxy/reconnect_steps.clj: a loopback
  stub whose sockets can die before the proxy notices, or swallow sends, and a
  reconnect held open through proxy/*sleep-fn*).

  Background:
    Given a restartable stub /cli server that assigns stream-id "s-1"
    And an acp remote is running against the restartable stub
    And the acp handshake has completed for session "S"

  @wip
  Scenario: a prompt written during the reconnect reaches the restarted server
    When the stub server dies
    And the proxy logs "reconnecting (attempt 1)"
    And the client writes prompt 3 on session "S"
    And the stub server comes back without stream "s-1"
    Then the restarted stub receives initialize, session/load "S", then prompt 3
    And the client receives exactly one response for prompt 3, the server's own

  @wip
  Scenario: a prompt written during a socket drop reaches the live server as soon as it acks the attach
    The server stays up and still holds stream "s-1" in its grace window, so
    the proxy reattaches. The command prints nothing, so only the attach-ack
    can tell the proxy that the held prompt may go.
    When the network between the proxy and the stub drops
    And the proxy logs "reconnecting (attempt 1)"
    And the client writes prompt 3 on session "S"
    And the network comes back and the stub acks the attach to "s-1"
    Then the live stub receives prompt 3 before the command prints anything
    And the client receives exactly one response for prompt 3, the server's own

  @wip
  Scenario: a server that predates attach-ack still gets the held prompt after a quiet attach
    No frame and no error within the quiet interval means the attach worked.
    When the network between the proxy and the stub drops
    And the proxy logs "reconnecting (attempt 1)"
    And the client writes prompt 3 on session "S"
    And the network comes back and the stub accepts the attach to "s-1" without a word
    Then the live stub receives prompt 3 before the command prints anything
    And the client receives exactly one response for prompt 3, the server's own

  @wip
  Scenario: giving up answers every pending request with an error before the remote exits
    When the client writes prompt 3 on session "S"
    And the stub receives prompt 3
    And the network between the proxy and the stub drops
    And the proxy logs "reconnecting (attempt 1)"
    And the client writes prompt 4 on session "S"
    And the reconnect window runs out
    Then the remote exits with code 1
    And the client receives one error response for prompt 3 mentioning "could not reconnect"
    And the client receives one error response for prompt 4 mentioning "could not reconnect"

  @wip
  Scenario: a send into a socket that is already dead does not stop the pump
    When the stub server's sockets die before the proxy sees the close
    And the client writes prompt 3 on session "S"
    And the stub server comes back without stream "s-1"
    Then the restarted stub receives prompt 3
    And the client writes prompt 4 on session "S"
    And the restarted stub receives prompt 4

  @wip
  Scenario: a half-open socket that swallows sends does not lose the prompt
    Given the stub's dead sockets swallow sends without an error
    When the stub server dies
    And the proxy logs "reconnecting (attempt 1)"
    And the client writes prompt 3 on session "S"
    And the stub server comes back without stream "s-1"
    Then the restarted stub receives prompt 3

  @wip
  Scenario: a prompt written while the proxy starts fresh is held for the new stream
    When the stub sends an "unknown stream s-1" error on the live socket
    And the client writes prompt 3 while the proxy is opening the new socket
    Then the new stub stream receives prompt 3 after the replayed handshake

  @wip
  Scenario: prompts the old server took but never answered fail loudly
    When the client writes prompt 3 on session "S"
    And the client writes prompt 5 on session "T"
    And the stub receives both prompts and dies without answering
    And the stub server comes back without stream "s-1"
    Then the client receives an error response for prompt 3 mentioning "restart"
    And the client receives an error response for prompt 5 mentioning "restart"
    And no response for prompt 3 or 5 is an end_turn
    And every response is on its own line

  @wip
  Scenario: a finished prompt is not answered again after a restart
    When the client writes prompt 3 on session "S"
    And the stub answers prompt 3 with end_turn in the same frame as a session/update
    And the stub server dies and comes back without stream "s-1"
    Then the client has received exactly one response for prompt 3

  @wip
  Scenario: the replayed session/load history never reaches the client
    When the stub server dies
    And the client writes prompt 3 on session "S"
    And the stub server comes back without stream "s-1"
    And the restarted stub answers initialize, replays 3 transcript updates for "S", then answers session/load, cut into 37-byte frames
    And the restarted stub answers prompt 3 with the update "aftersbx1" and end_turn
    Then the only session/update text the client receives after the restart is "aftersbx1"
    And the client receives no response to the replayed initialize or session/load

  @wip
  Scenario: a prompt flushed after a quiet attach fails loudly when the unknown-stream error comes late
    The quiet interval guessed wrong: the server had forgotten the stream. The
    prompt is answered with an error, never left hanging.
    When the network between the proxy and the stub drops
    And the proxy logs "reconnecting (attempt 1)"
    And the client writes prompt 3 on session "S"
    And the network comes back and the stub accepts the attach to "s-1" without a word
    And the stub receives prompt 3
    And the stub then says "unknown stream-id: s-1" and starts a new stream
    Then the client receives an error response for prompt 3 mentioning "restart"
    And every response is on its own line

  @wip
  Scenario: COMPAT the attach-ack never reaches the client and the replayed buffer follows it in order
    When the network between the proxy and the stub drops
    And the proxy logs "reconnecting (attempt 1)"
    And the network comes back, the stub acks the attach to "s-1" and replays a buffered update
    And the client writes prompt 3 on session "S"
    Then the live stub receives prompt 3 before the command prints anything
    And the client sees the buffered update once, before the answer to prompt 3, and never an attach-ack

  @wip
  Scenario: COMPAT a server without attach-ack that replays a buffer still gets the held prompt
    When the network between the proxy and the stub drops
    And the proxy logs "reconnecting (attempt 1)"
    And the client writes prompt 3 on session "S"
    And the network comes back, the stub replays a buffered update on the attach to "s-1" without an ack
    Then the live stub receives prompt 3 before the command prints anything
    And the client sees the buffered update once, before the answer to prompt 3, and never an attach-ack

  @wip
  Scenario: giving up after a failed fresh start answers the unanswered prompt with an error
    When the client writes prompt 3 on session "S"
    And the stub receives prompt 3
    And the stub refuses new connections and says "unknown stream-id: s-1" on the live socket
    Then the remote exits with code 1
    And the client receives one error response for prompt 3 mentioning "could not reconnect"
