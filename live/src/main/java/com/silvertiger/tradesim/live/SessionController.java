package com.silvertiger.tradesim.live;

import com.silvertiger.tradesim.persistence.SimulationStore.SavedAccount;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Turns HTTP requests into questions for {@link LiveSessions}. No decisions are made here. */
@RestController
@RequestMapping("/api")
class SessionController {

    record DataSet(String name, long events, boolean practice) { }

    record Account(long id, String name, String dataSet, double progress, long equity, long startingCash, boolean finished) { }

    record Catalog(List<DataSet> dataSets, List<Account> accounts) { }

    record StartRequest(String dataSet) { }

    record ReplayRequest(Action action, Double speed) { enum Action { PLAY, PAUSE, STEP } }

    record CloseRequest(String symbol) { }

    record Problem(String message) { }

    private final LiveSessions sessions;

    SessionController(LiveSessions sessions) { this.sessions = sessions; }

    @GetMapping("/catalog")
    Catalog catalog() throws SQLException {
        return new Catalog(
                sessions.dataSets().stream().map(d -> new DataSet(d.name(), d.eventCount(), d.name().equals(LiveSessions.PRACTICE))).toList(),
                sessions.accounts().stream().map(SessionController::account).toList());
    }

    private static Account account(SavedAccount a) {
        double progress = a.finished() ? 1 : a.data().eventCount() == 0 ? 0 : a.eventCursor() / (double) a.data().eventCount();
        return new Account(a.id(), a.name(), a.data().name(), progress, a.equityCents(), a.startingCashCents(), a.finished());
    }

    @PostMapping("/sessions")
    AccountView start(@RequestBody StartRequest r) throws SQLException { return sessions.start(r.dataSet()).latest(); }

    @PostMapping("/sessions/{id}/open")
    AccountView open(@PathVariable long id) throws SQLException { return sessions.resume(id).latest(); }

    @GetMapping("/sessions/{id}")
    AccountView view(@PathVariable long id) { return sessions.get(id).latest(); }

    @PostMapping("/sessions/{id}/orders")
    CompletableFuture<LiveAccount.Outcome> order(@PathVariable long id, @RequestBody OrderRequest r) {
        return sessions.get(id).submit(r);
    }

    @DeleteMapping("/sessions/{id}/orders/{orderId}")
    CompletableFuture<LiveAccount.Outcome> cancel(@PathVariable long id, @PathVariable long orderId) {
        return sessions.get(id).cancel(orderId);
    }

    @PostMapping("/sessions/{id}/close-position")
    CompletableFuture<LiveAccount.Outcome> closePosition(@PathVariable long id, @RequestBody CloseRequest r) {
        return sessions.get(id).closePosition(r.symbol());
    }

    @PostMapping("/sessions/{id}/replay")
    CompletableFuture<AccountView> replay(@PathVariable long id, @RequestBody ReplayRequest r) {
        LiveAccount a = sessions.get(id);
        if (r.action() == null) throw new Refused("Choose play, pause or step");
        return switch (r.action()) {
            case PLAY -> a.play(r.speed() == null ? 1 : r.speed());
            case PAUSE -> a.pause();
            case STEP -> a.step();
        };
    }

    @ExceptionHandler
    ResponseEntity<Problem> refused(Refused e) { return ResponseEntity.badRequest().body(new Problem(e.getMessage())); }

    @ExceptionHandler
    ResponseEntity<Problem> unreadable(HttpMessageNotReadableException e) {
        return ResponseEntity.badRequest().body(new Problem("That request couldn't be understood"));
    }

    @ExceptionHandler
    ResponseEntity<Problem> database(SQLException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new Problem("Can't reach the database. Check that it is running, then try again"));
    }
}
