package ua.playauto

import ua.playauto.TripCoordinator.Input

suspend fun replay(repo: TripRepository): Live {
    val model = TripCoordinator()
    val writer = TripWriter(repo)
    val utc = System.currentTimeMillis() - 96_000
    suspend fun send(ms: Long, event: Input) {
        for (effect in model.step(event, ms)) writer.apply(effect, utc + ms, "demo")
    }
    send(0, Input.Project(Projection.ON))
    send(0, Input.Start("auto"))
    send(0, Input.Reading(Pid.SPEED, 0.0))
    send(0, Input.Reading(Pid.RPM, 800.0))
    send(0, Input.Reading(Pid.TEMP, 42.0))
    send(1_000, Input.Reading(Pid.SPEED, 0.0))
    send(1_000, Input.Reading(Pid.RPM, 800.0))
    send(2_000, Input.Reading(Pid.SPEED, 36.0))
    send(2_000, Input.Reading(Pid.RPM, 1726.0))
    send(3_000, Input.Reading(Pid.SPEED, 36.0))
    send(3_000, Input.Reading(Pid.RPM, 1726.0))
    send(10_000, Input.Reading(Pid.TEMP, 83.0))
    send(10_000, Input.Project(Projection.OFF))
    send(20_000, Input.Reading(Pid.SPEED, 99.0)) // Must not be stored.
    send(30_000, Input.Project(Projection.ON))
    send(30_000, Input.Reading(Pid.SPEED, 50.0))
    send(30_000, Input.Reading(Pid.RPM, 1600.0))
    send(31_000, Input.Reading(Pid.SPEED, 50.0))
    send(31_000, Input.Reading(Pid.RPM, 1600.0))
    send(35_000, Input.Reading(Pid.RPM, 1600.0))
    send(36_000, Input.Project(Projection.OFF))
    send(96_000, Input.Tick)
    return Live(projection = Projection.OFF, lastUtc = utc + 35_000, source = "demo",
        supported = setOf(Pid.SPEED, Pid.RPM, Pid.TEMP), message = label("demo_ok"),
        values = mapOf(Pid.SPEED to 50.0, Pid.TEMP to 83.0, Pid.RPM to 1600.0))
}
