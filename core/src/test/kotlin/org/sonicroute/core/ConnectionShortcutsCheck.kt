package org.sonicroute.core

fun main() {
    val a = NotificationPeer("peer-a", "session-a")
    val b = NotificationPeer("peer-b", "session-b")
    val source = PcAudioSource(a.session, a.fingerprint, PcAudioOffer.AVAILABLE)
    val idle = PcListeningState(listOf(source))
    fun plan(peers: List<NotificationPeer> = listOf(a), listening: PcListeningState = idle, pcm: Boolean = true,
        screen: NotificationShare? = null, audio: NotificationShare? = null, consent: Boolean = false) =
        connectionShortcuts(peers, peers.size > 1, listening, pcm, screen, audio, consent)
    fun expect(name: String, value: Boolean) { check(value) { name }; println("PASS $name") }

    expect("offline gives connection management and an explicit stop",
        plan(emptyList()).map { it.action } == listOf(ConnectionAction.OPEN_PC, ConnectionAction.STOP_LAN))
    val first = plan()
    expect("all three directions have one authenticated target and require no target picker", first.map { it.action } ==
        listOf(ConnectionAction.LISTEN, ConnectionAction.PHONE_AUDIO, ConnectionAction.SCREEN) &&
        first.all { it.targets == listOf(a) && !it.choosePeer && !it.runsInService })
    expect("unsupported playback does not offer PC listening", plan(pcm = false).none { it.action == ConnectionAction.LISTEN } &&
        plan(listening = PcListeningState(listOf(source.copy(offer = PcAudioOffer.UNSUPPORTED)))).none { it.action == ConnectionAction.LISTEN })
    expect("multiple connected PCs require a picker even when only one has a listening offer",
        plan(listOf(b, a)).all { it.choosePeer } && plan(listOf(a, b)).first().targets == listOf(a))
    expect("an offer from a previous attachment cannot target a replacement socket",
        plan(listOf(a.copy(session = "new"))).none { it.action == ConnectionAction.LISTEN })

    val tickets = ConnectionActionTickets()
    val original = tickets.publish(first)
    val start = first.first()
    val oldId = original.getValue(start)
    expect("unchanged status keeps its PendingIntent identity", tickets.publish(first) == original)
    expect("forged, background and locked activity launches cannot spend the action",
        tickets.take("guessed", first, false, true) == null && tickets.take(oldId, first, true, true) == null &&
        tickets.take(oldId, first, false, false) == null)
    expect("one unlocked foreground tap can start only its original direction",
        tickets.take(oldId, first, false, true) == start && tickets.take(oldId, first, false, true) == null &&
        tickets.publish(first)[start] != oldId)
    val waiting = plan(listening = idle.copy(selection = PcAudioSelection(source, PcListenPhase.WAITING, "first")))
    val playing = plan(listening = idle.copy(selection = PcAudioSelection(source, PcListenPhase.PLAYING, "first")))
    expect("waiting and playing expose the same exact stop request in the first slot",
        waiting.first() == playing.first() && playing.first() == ConnectionShortcut(ConnectionAction.STOP_LISTEN, listOf(a), "first"))
    val stop = playing.first()
    val stopId = tickets.publish(playing).getValue(stop)
    val restarted = plan(listening = idle.copy(selection = PcAudioSelection(source, PcListenPhase.PLAYING, "second")))
    expect("an earlier stop cannot cancel a later stream on the same peer", tickets.take(stopId, restarted, true, false) == null)
    expect("stopping an exact stream requires no projection or unlock and consumes the ticket once",
        tickets.take(stopId, playing, true, false) == stop && tickets.take(stopId, playing, true, false) == null)
    val grant = NotificationShare(a, "17")
    val casting = plan(screen = grant)
    val audio = plan(audio = grant)
    expect("screen and phone audio have fixed stop positions and replacement actions bind the active grant",
        casting[2] == ConnectionShortcut(ConnectionAction.STOP_SCREEN, listOf(a), "17") && casting[1].replaces == grant &&
        audio[1] == ConnectionShortcut(ConnectionAction.STOP_PHONE_AUDIO, listOf(a), "17") && audio[2].replaces == grant)
    val castTickets = tickets.publish(casting)
    val recast = plan(screen = grant.copy(grant = "18"))
    expect("a delayed stop or proposed switch cannot affect a new projection on the same session",
        tickets.take(castTickets.getValue(casting[2]), recast, true, false) == null &&
        tickets.take(castTickets.getValue(casting[1]), recast, false, true) == null)
    val departed = tickets.publish(first)
    tickets.publish(plan(emptyList()))
    expect("disconnection and service replacement invalidate earlier actions", tickets.take(departed.getValue(start), first, false, true) == null &&
        ConnectionActionTickets().take(oldId, first, false, true) == null)
    expect("pending local approval has a foreground entry and cannot silently start another projection",
        plan(consent = true).map { it.action } == listOf(ConnectionAction.LISTEN, ConnectionAction.OPEN_PC))
    checkLocalCopyNotificationActions()
}

private fun checkLocalCopyNotificationActions() {
    val gain = LocalCopyGainRequests()
    val tickets = ConnectionActionTickets()
    fun shortcut(route: String = "first") = gain.muteChange()?.let {
        ConnectionShortcut(ConnectionAction.LOCAL_COPY_GAIN, request = route, localGain = it)
    }
    check(shortcut() == null)
    check(gain.confirm(LocalCopyGain()))
    val slider = checkNotNull(gain.request(37))
    check(shortcut() == null && gain.confirm(slider))
    val mute = checkNotNull(shortcut())
    check(mute.localGain == LocalCopyVolumeChange(slider, 0))
    val muteId = tickets.publish(listOf(mute)).getValue(mute)
    check(tickets.take(muteId, listOf(checkNotNull(shortcut("replacement"))), true, false) == null)
    check(tickets.take(muteId, listOf(mute), true, false) == mute && tickets.take(muteId, listOf(mute), true, false) == null)
    val silent = checkNotNull(gain.request(0))
    check(shortcut() == null && gain.confirm(silent))
    val unmute = checkNotNull(shortcut())
    check(unmute.localGain == LocalCopyVolumeChange(silent, 37))
    val unmuteId = tickets.publish(listOf(unmute)).getValue(unmute)
    val restored = checkNotNull(gain.request(37))
    check(gain.confirm(restored))
    val mutedAgain = checkNotNull(gain.request(0))
    check(gain.confirm(mutedAgain) && tickets.take(unmuteId, listOf(checkNotNull(shortcut())), true, false) == null)
    check(LocalCopyGainRequests().muteChange() == null)
}
