package dev.apksim.peer;

/**
 * Not exported: another app reaches it only through this app's PendingIntent (PeerService.pendingIntents), whose
 * fill-in intent carries the question. It answers as AnswerActivity does.
 */
public class BuyActivity extends AnswerActivity {}
