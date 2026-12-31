package convex.social;

import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import convex.auth.did.DID;
import convex.auth.did.DIDKeyAuthorizer;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Sets;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.etch.EtchStore;
import convex.lattice.LatticeHost;
import convex.lattice.MergeConflictException;
import convex.lattice.cursor.Root;

class RoomsTest {
	private final AKeyPair alice=AKeyPair.createSeeded(931);
	private final AKeyPair bob=AKeyPair.createSeeded(932);
	private final AKeyPair relay=AKeyPair.createSeeded(933);
	private final Rooms rooms=new Rooms(new Root<>());

	private Rooms replica(AtomicLong time) {
		return new Rooms(new Root<>(),DIDKeyAuthorizer.CONVEX,() -> CVMLong.create(time.getAndIncrement()));
	}

	@Test void managementEditsStampOnlyTheWrapper() {
		var time=new AtomicLong(20);
		var local=replica(time);
		var managed=local.create(alice,"One");
		assertEquals(20,managed.timestamp());
		var id=managed.roomID();
		var peer=bob.getAccountKey();
		local.join(managed.genesis());
		managed.setWriter(alice.getAccountKey(),true);
		managed.setSource(peer,false);
		managed.setMetadataSource(null);
		managed.room().post(alice,"hello");
		managed.room().updateMetadata(m -> m.assoc(Keywords.NAME,Strings.create("Local")));
		assertEquals(21,time.get());
		managed.setSource(peer,true);
		managed.setSource(peer,true);
		assertEquals(21,managed.timestamp());
		managed.setShare(peer,true);
		managed.setWriter(peer,true);
		managed.setMetadataSource(peer);
		managed.setMetadataSource(peer);
		assertEquals(24,managed.timestamp());
		assertEquals(25,time.get());
		var wrapper=(AHashMap<?,?>)local.value().get(id);
		assertEquals(CVMLong.create(24),wrapper.get(Keyword.intern("ts")));
		assertEquals(Sets.of(DID.forKey(alice.getAccountKey()),DID.forKey(peer)),wrapper.get(Keyword.intern("writers")));
		assertEquals(Sets.of(DID.forKey(peer)),wrapper.get(Keyword.intern("sources")));
		assertEquals(Sets.of(DID.forKey(peer)),wrapper.get(Keyword.intern("shares")));
		assertEquals(DID.forKey(peer),wrapper.get(Keyword.intern("metadata-from")));
		assertEquals(managed.room().value(),wrapper.get(RoomManager.ROOM));
		var page=managed.pageFor(peer,null,10);
		assertFalse(page.containsKey(RoomManager.TS));
		assertFalse(page.containsKey(Keyword.intern("shares")));
		assertFalse(page.containsKey(Keyword.intern("sources")));
	}

	@Test void trustedRestoreCombinesPostsAndKeepsTheNewerPolicyPerRoom() {
		var original=replica(new AtomicLong(10));
		var a=original.create(alice,"One");
		var id=a.roomID();
		a.setWriter(bob.getAccountKey(),true);
		a.room().updateMetadata(m -> m.assoc(Keywords.NAME,Strings.create("Stored")));
		var time=new AtomicLong(100);
		var restored=replica(time);
		restored.mergeReplica(original.value());
		assertEquals(original.value(),restored.value());
		assertEquals(100,time.get());
		var b=restored.get(id);
		var history=a.room().post(bob,"offline before revocation");
		var another=original.create(alice,"Two");
		var newer=b.room().post(alice,"online");
		b.setWriter(bob.getAccountKey(),false);
		b.setShare(relay.getAccountKey(),true);
		b.room().updateMetadata(m -> m.assoc(Keywords.NAME,Strings.create("Mine")));
		restored.mergeReplica(original.value());
		assertEquals(2,restored.count());
		assertNotNull(restored.get(another.roomID()));
		assertEquals(101,b.timestamp());
		assertEquals(102,time.get());
		assertEquals(Strings.create("Mine"),b.room().name());
		assertNotNull(b.room().get(history));
		assertNotNull(b.room().get(newer));
		assertThrows(IllegalArgumentException.class,() -> b.room().post(bob,"revoked"));
		var before=restored.value();
		restored.mergeReplica(original.value());
		assertSame(before,restored.value());
		original.mergeReplica(restored.value());
		assertEquals(101,a.timestamp());
		assertTrue(a.sharesWith(relay.getAccountKey()));
		assertEquals(a.room().history(null,10),b.room().history(null,10));
		assertEquals(Strings.create("Stored"),a.room().name());
		assertThrows(IllegalArgumentException.class,() -> a.room().post(bob,"revoked"));
	}

	@Test void leavesSurviveBackupsAndNewerRejoinsAreExplicit() {
		var time=new AtomicLong(10);
		var original=replica(time);
		var manager=original.create(alice,"Leave");
		var id=manager.roomID();
		var active=original.value();
		var other=replica(new AtomicLong(30));
		other.mergeReplica(active);
		assertTrue(original.leave(id));
		assertFalse(original.leave(id));
		assertEquals(12,time.get());
		assertEquals(Maps.of(RoomManager.TS,11L),original.value().get(id));
		original.mergeReplica(active);
		assertNull(original.get(id));
		other.mergeReplica(original.value());
		assertNull(other.get(id));
		assertEquals(0,other.count());
		var backup=other.value();
		var next=other.join(manager.genesis());
		assertEquals(30,next.timestamp());
		original.mergeReplica(other.value());
		original.mergeReplica(backup);
		assertEquals(1,original.count());
		assertEquals(id,original.idAt(0));
		assertTrue(original.get(id).writers().isEmpty());
	}

	@Test void tiesKeepHeldGrantsAndBadRecordsCannotInstallPermissions() {
		var one=replica(new AtomicLong(1));
		var a=one.create(alice,"One");
		var two=replica(new AtomicLong(2));
		two.mergeReplica(one.value());
		var b=two.get(a.roomID());
		a.setSource(relay.getAccountKey(),true);
		b.setShare(relay.getAccountKey(),true);
		var post=b.room().post(alice,"hello");
		one.mergeReplica(two.value());
		assertNotNull(a.room().get(post));
		assertTrue(a.acceptsFrom(relay.getAccountKey()));
		assertFalse(a.sharesWith(relay.getAccountKey()));
		var held=one.value();
		var entry=(AHashMap<?,?>)two.value().get(a.roomID());
		one.mergeReplica(Index.create(a.roomID(),entry.dissoc(RoomManager.TS)));
		one.mergeReplica(Index.create(a.roomID(),entry.assoc(RoomManager.TS,CVMLong.create(10)).assoc(Keyword.intern("shares"),Blob.EMPTY)));
		one.mergeReplica(Index.create(rooms.create(bob,"Other").roomID(),entry));
		assertSame(held,one.value());
	}

	@Test void oldPrivateRecordsRetainDirectGrantsWithoutPromotingAttestations() {
		var manager=rooms.create(alice,"Legacy");
		var peer=relay.getAccountKey();
		var actor=Strings.create("research-agent");
		var author=DID.forKey(alice.getAccountKey());
		var old=Maps.of(RoomManager.ROOM,manager.room().value(),Keyword.intern("writers"),
			Sets.of(Vectors.create(author,alice.getAccountKey()),Vectors.create(actor,bob.getAccountKey())),
			Keyword.intern("metadata-from"),peer,
			Keyword.intern("receive"),Sets.of(peer),Keyword.intern("share"),Sets.of(peer));
		Index<Blob,ACell> oldIndex=Index.create(manager.roomID(),old);
		var local=new Rooms(Root.create(oldIndex));
		var legacy=local.get(manager.roomID());
		assertEquals(0,legacy.timestamp());
		assertTrue(legacy.acceptsFrom(peer));
		assertTrue(legacy.sharesWith(peer));
		assertEquals(Set.of(author),legacy.writers());
		assertFalse(legacy.canPost(actor,bob.getAccountKey()));
		assertFalse(legacy.canPost(DID.forKey(bob.getAccountKey()),bob.getAccountKey()));
		assertEquals(DID.forKey(peer),legacy.metadataSource());
		assertSame(oldIndex,local.value());
		var restored=new Rooms(new Root<>());
		restored.mergeReplica(oldIndex);
		assertEquals(legacy.writers(),restored.get(manager.roomID()).writers());
		legacy.setShare(peer,false);
		assertTrue(legacy.timestamp()>0);
		assertTrue(legacy.acceptsFrom(peer));
		assertFalse(legacy.sharesWith(peer));
		assertFalse(((AHashMap<?,?>)local.value().get(manager.roomID())).containsKey(Keyword.intern("receive")));
	}

	@Test void liveAuthorityChangesApplyWithoutRewritingGrantsOrHistory() {
		var author=Strings.create("did:convex:13");
		var venue=Strings.create("did:convex:42");
		var a=alice.getAccountKey();
		var b=bob.getAccountKey();
		var peer=relay.getAccountKey();
		var current=new AtomicReference<DIDKeyAuthorizer>((did,key) ->
			author.equals(did) && (a.equals(key) || b.equals(key)) || venue.equals(did) && peer.equals(key));
		var local=rooms.withAuthorities(current::get);
		var managed=local.join(RoomLattice.createGenesis(alice,"Room",null,venue));
		managed.setWriter(author,true);
		managed.setSource(venue,true);
		managed.setShare(venue,true);
		managed.followSource(peer,current.get());
		assertEquals(DID.forKey(peer),managed.metadataSource());
		managed.followSource();
		assertEquals(venue,managed.metadataSource());
		assertTrue(managed.canPost(author,b));
		assertFalse(rooms.get(managed.roomID()).canPost(author,a));
		var first=managed.room().post(author,alice::signData,"before",null);
		var snapshot=local.snapshot().get(managed.roomID());
		var before=local.value();
		current.set((did,key) -> author.equals(did) && b.equals(key) || venue.equals(did) && a.equals(key));
		assertTrue(snapshot.canPost(author,a));
		assertTrue(snapshot.trustsMetadataFrom(peer));
		assertTrue(snapshot.acceptsFrom(peer));
		assertNotNull(snapshot.pageFor(peer,null,1));
		assertFalse(managed.canPost(author,a));
		assertFalse(managed.receive(peer,snapshot.room().value()));
		assertFalse(managed.trustsMetadataFrom(peer));
		assertNull(managed.pageFor(peer,null,1));
		assertTrue(managed.trustsMetadataFrom(a));
		assertFalse(managed.adoptMetadata(peer,snapshot.room().value()));
		assertNotNull(managed.pageFor(a,null,1));
		assertSame(before,local.value());
		assertThrows(IllegalArgumentException.class,() -> managed.room().post(author,alice::signData,"stale",null));
		var next=managed.room().post(author,bob::signData,"after",null);
		assertNotNull(managed.room().get(first));
		assertEquals(snapshot.timestamp(),managed.timestamp());

		var subscriber=new Rooms(new Root<>()).withAuthorities(current::get).join(managed.genesis());
		subscriber.followSource();
		assertTrue(subscriber.adoptMetadata(a,managed.room().value()));
		subscriber.setSource(venue,true);
		subscriber.setWriter(author,true);
		assertTrue(subscriber.receive(a,managed.room().value()));
		assertNull(subscriber.room().get(first));
		assertNotNull(subscriber.room().get(next));
	}

	@Test void oldDelegatesConferNoWriterRightsEvenWhenTheVenueKeyIsAuthorised() {
		var managed=rooms.create(alice,"Old");
		var id=managed.roomID();
		var actor=Strings.create("did:convex:13");
		var peer=relay.getAccountKey();
		var venue=DID.forKey(peer);
		var delegates=Keyword.intern("delegates");
		var old=((AHashMap<?,?>)rooms.value().get(id)).assoc(delegates,Sets.of(Vectors.create(actor,venue)));
		Index<Blob,ACell> backup=Index.create(id,old);
		DIDKeyAuthorizer identity=(did,key) -> actor.equals(did) && peer.equals(key);
		var local=new Rooms(Root.create(backup)).withAuthorities(() -> identity);
		var live=local.get(id);
		assertFalse(live.canPost(actor,peer));
		assertFalse(live.canPost(venue,peer));
		assertSame(backup,local.value());
		var restored=new Rooms(new Root<>()).withAuthorities(() -> identity);
		restored.mergeReplica(backup);
		assertFalse(restored.get(id).canPost(actor,peer));
		assertFalse(((AHashMap<?,?>)restored.value().get(id)).containsKey(delegates));
		live.setWriter(actor,true);
		assertTrue(live.canPost(actor,peer));
		assertFalse(((AHashMap<?,?>)local.value().get(id)).containsKey(delegates));
	}

	@Test void venueSignerNeedsBothAnAuthorisedBindingAndAnAdmittedActorDID() {
		var actor=Strings.create("did:example:venue:research");
		var other=Strings.create("did:example:venue:other");
		var peer=relay.getAccountKey();
		DIDKeyAuthorizer identity=(did,key) -> (actor.equals(did) || other.equals(did)) && peer.equals(key);
		var managed=rooms.withAuthorities(() -> identity).create(alice,"Room");
		managed.setWriter(actor,true);
		assertFalse(managed.canPost(DID.forKey(peer),peer));
		assertFalse(managed.canPost(other,peer));
		assertFalse(managed.canPost(actor,bob.getAccountKey()));
		var id=managed.room().post(actor,relay::signData,"attested",null);
		assertEquals(actor,managed.room().get(id).actor());
		assertEquals(peer,managed.room().get(id).signer());
		var receiver=new Rooms(new Root<>());
		var subscription=receiver.join(managed.genesis());
		subscription.setSource(bob.getAccountKey(),true);
		subscription.setWriter(actor,true);
		assertTrue(subscription.receive(bob.getAccountKey(),managed.room().value()));
		assertNull(subscription.room().get(id));
		var authorised=receiver.withAuthorities(() -> identity).get(managed.roomID());
		assertTrue(authorised.receive(bob.getAccountKey(),managed.room().value()));
		assertEquals(managed.room().get(id),subscription.room().get(id));
		authorised.setWriter(actor,false);
		assertFalse(authorised.canPost(actor,peer));
	}

	@Test void hostedWritersShareOneSignerButNeverInheritGrants() {
		var key=alice.getAccountKey();
		var venue=DID.forKey(key);
		var user=venue.append(":u:sample");
		var agent=user.append(":g:scout");
		var manager=rooms.create(alice,"Hosted");
		assertFalse(manager.canPost(user,key));
		manager.setWriter(user,true);
		assertFalse(manager.canPost(agent,key));
		manager.setWriter(agent,true);
		assertFalse(manager.canPost(user.append(":g:other"),key));
		assertFalse(manager.canPost(agent,bob.getAccountKey()));
		var permissive=rooms.withAuthorities(() -> (did,k) -> true).get(manager.roomID());
		assertFalse(permissive.canPost(agent,bob.getAccountKey()));
		var restricted=rooms.withAuthorities(() -> (did,k) -> user.equals(did) && key.equals(k)).get(manager.roomID());
		assertTrue(restricted.canPost(user,key));
		assertFalse(restricted.canPost(agent,key));
		assertTrue(restricted.canPost(venue,key));
		var strict=rooms.withAuthorities(() -> DIDKeyAuthorizer.STRICT).get(manager.roomID());
		assertTrue(strict.canPost(venue,key));
		assertFalse(strict.canPost(agent,key));
		assertTrue(rooms.withAuthorities(() -> DIDKeyAuthorizer.CONVEX).get(manager.roomID()).canPost(agent,key));
		assertThrows(IllegalArgumentException.class,() -> manager.setWriter(user.append("::bad"),true));
		assertThrows(IllegalArgumentException.class,() -> manager.setShare(agent,true));
		assertThrows(IllegalArgumentException.class,() -> manager.setSource(agent,true));
		assertThrows(IllegalArgumentException.class,() -> manager.setMetadataSource(agent));

		var question=manager.room().post(user,alice::signData,"Ready?",null);
		var answer=manager.room().post(agent,alice::signData,"Yes",question);
		var subscriber=new Rooms(new Root<>()).join(manager.genesis());
		subscriber.setWriter(agent,true);
		subscriber.setSource(key,true);
		assertTrue(subscriber.receive(key,manager.room().value()));
		assertNull(subscriber.room().get(question));
		assertEquals(agent,subscriber.room().get(answer).actor());
		assertEquals(key,subscriber.room().get(answer).signer());
		assertEquals(question,subscriber.room().get(answer).replyTo());
		manager.setWriter(agent,false);
		assertTrue(manager.canPost(user,key));
		assertThrows(IllegalArgumentException.class,() -> manager.room().post(agent,alice::signData,"again",null));
		var restored=new Rooms(new Root<>());
		restored.mergeReplica(rooms.value());
		var copy=restored.get(manager.roomID());
		assertTrue(copy.canPost(user,key));
		assertFalse(copy.canPost(agent,key));
		assertEquals(manager.room().get(answer),copy.room().get(answer));
	}

	@Test void hostedCreatorAndFeedPreserveTheFullAuthor() {
		var user=DID.forKey(alice.getAccountKey()).append(":u:sample");
		var agent=user.append(":g:scout");
		var genesis=RoomLattice.createGenesis(alice,"Hosted",user,null);
		var local=rooms.join(genesis);
		assertEquals(user,local.room().creatorDID());
		assertThrows(IllegalArgumentException.class,() -> rooms.join(RoomLattice.createGenesis(bob,"Hosted",user,null)));
		local.setWriter(agent,true);
		var event=SocialEvent.draft(agent,10,"Hello");
		event.put(RoomLattice.ROOM,local.roomID());
		assertThrows(IllegalArgumentException.class,() -> event.sign(bob));
		var signed=event.sign(alice);
		assertEquals(signed.indexKey(),local.room().include(signed.value()));
		var feed=PublicFeed.create(bob);
		feed.events().include(signed.value());
		var reader=PublicFeed.replica(feed.ownerDID());
		reader.merge(feed.value());
		assertSame(signed.value(),reader.events().get(signed.indexKey()));
	}

	@Test void grantsRejectMalformedIdentitiesAndKeepDirectKeysPinned() {
		var managed=rooms.withAuthorities(() -> (did,key) -> true).create(alice,"Room");
		var peer=relay.getAccountKey();
		managed.setSource(peer,true);
		assertFalse(managed.acceptsFrom(bob.getAccountKey()));
		assertFalse(managed.canPost(DID.forKey(alice.getAccountKey()),peer));
		var before=rooms.value();
		var entry=(AHashMap<?,?>)before.get(managed.roomID());
		for (var bad:Set.of(Strings.create("bob"),Strings.create("did:convex:13#key"),Strings.create("did:key:bad"))) {
			assertThrows(IllegalArgumentException.class,() -> managed.setWriter(bad,true));
			assertThrows(IllegalArgumentException.class,() -> managed.setSource(bad,true));
			assertThrows(IllegalArgumentException.class,() -> managed.setShare(bad,true));
			assertThrows(IllegalArgumentException.class,() -> managed.setMetadataSource(bad));
			rooms.mergeReplica(Index.create(managed.roomID(),entry.assoc(RoomManager.TS,CVMLong.create(Long.MAX_VALUE))
				.assoc(Keyword.intern("sources"),Sets.of(bad))));
		}
		assertSame(before,rooms.value());
	}

	@Test void privateCollectionPinsRoomsAndNeverJoinsOnDelivery() {
		var first=rooms.create(alice,"Same");
		var second=rooms.create(alice,"Same");
		assertNotEquals(first.roomID(),second.roomID());
		assertEquals(2,rooms.count());
		var copy=rooms.snapshot();
		assertNotNull(copy.get(copy.idAt(0)));
		assertNotNull(copy.get(copy.idAt(1)));
		assertThrows(UnsupportedOperationException.class,() -> rooms.merge(copy.value()));
		var post=first.room().post(alice,"hello");
		var genesis=first.room().getLattice().genesis();
		assertNotNull(rooms.join(genesis).room().get(post));
		assertEquals(0,second.room().count());
		assertEquals(0,copy.get(first.roomID()).room().count());
		assertTrue(rooms.leave(first.roomID()));
		assertFalse(rooms.leave(first.roomID()));
		assertNull(rooms.get(first.roomID()));
		assertFalse(first.acceptsFrom(relay.getAccountKey()));
		assertThrows(IllegalArgumentException.class,() -> first.room().post(alice,"gone"));
		var rejoined=rooms.join(genesis);
		assertFalse(rejoined.canPost(DID.forKey(alice.getAccountKey()),alice.getAccountKey()));
		assertEquals(0,rejoined.room().count());
	}

	@Test void repeatedManagerLookupsCountOnlyTextAcrossSnapshotsAndRejoin() {
		var manager=rooms.create(alice,"Research","Opening question");
		var id=manager.roomID();
		assertEquals(0,rooms.get(id).room().count());
		var first=manager.room().post(alice,"first");
		manager.room().repost(alice,first);
		var snapshot=rooms.snapshot();
		assertEquals(1,rooms.get(id).room().count());
		assertEquals(2,snapshot.get(id).room().events().count());
		manager.room().post(alice,"second");
		assertEquals(2,rooms.get(id).room().count());
		assertEquals(1,snapshot.get(id).room().count());
		assertEquals(2,rooms.get(id).room().count());
		assertTrue(rooms.leave(id));
		assertEquals(0,rooms.join(manager.genesis()).room().count());
		assertEquals(1,snapshot.get(id).room().count());
	}

	@Test void relayAndWriterPermissionsAreIndependent() {
		var origin=rooms.create(alice,"Research");
		var local=new Rooms(new Root<>()).join(origin.room().getLattice().genesis());
		var peer=relay.getAccountKey();
		var first=origin.room().post(alice,"one");
		origin.room().updateMetadata(m -> m.assoc(Keywords.NAME,Strings.create("Local")));
		assertNull(origin.pageFor(peer,null,20));
		assertNull(origin.metadataFor(peer));
		origin.setShare(peer,true);
		var page=origin.pageFor(peer,null,20);
		assertEquals(origin.room().getLattice().zero().assoc(RoomLattice.EVENTS,origin.room().entriesBefore(null,20)),page);
		assertFalse(local.receive(peer,page));
		local.setSource(peer,true);
		assertTrue(local.receive(peer,page));
		assertEquals(0,local.room().count());
		local.setWriter(alice.getAccountKey(),true);
		assertTrue(local.receive(peer,page));
		assertNotNull(local.room().get(first));
		assertFalse(local.receive(peer,rooms.create(bob,"Other").room().value()));
		assertFalse(local.sharesWith(peer));
		assertThrows(IllegalArgumentException.class,() -> local.room().post(relay,"relay"));
		local.setWriter(alice.getAccountKey(),false);
		origin.room().post(alice,"two");
		local.receive(peer,origin.room().value());
		assertEquals(1,local.room().count());
		assertEquals(local.room().initialName(),local.room().name());
		local.setSource(peer,false);
		assertFalse(local.receive(peer,page));
		origin.setShare(peer,false);
		assertNull(origin.pageFor(peer,null,1));
	}

	@Test void authorisedAgentAndExplicitMetadataSource() {
		var peer=relay.getAccountKey();
		var genesis=RoomLattice.createGenesis(alice,"Room",null,DID.forKey(peer));
		var actor=Strings.create("did:convex:13");
		var local=rooms.withAuthorities(() -> (did,key) -> actor.equals(did) && bob.getAccountKey().equals(key)).join(genesis);
		local.setWriter(actor,true);
		local.room().post(actor,bob::signData,"answer",null);
		assertThrows(IllegalArgumentException.class,() -> local.room().post(bob,"myself"));
		var manager=new Rooms(new Root<>()).join(genesis);
		manager.setShare(alice.getAccountKey(),true);
		manager.room().updateMetadata(m -> m.assoc(Keywords.NAME,Strings.create("Updated")));
		var record=manager.metadataFor(alice.getAccountKey());
		assertFalse(record.containsKey(RoomLattice.EVENTS));
		assertFalse(local.adoptMetadata(peer,record));
		assertThrows(IllegalArgumentException.class,() -> local.followSource(bob.getAccountKey(),DIDKeyAuthorizer.CONVEX));
		local.followSource(peer,DIDKeyAuthorizer.CONVEX);
		assertFalse(local.adoptMetadata(bob.getAccountKey(),record));
		assertTrue(local.adoptMetadata(peer,record));
		assertEquals(manager.room().name(),local.room().name());
		assertEquals(1,local.room().count());
		assertFalse(local.acceptsFrom(peer));
		local.setMetadataSource(null);
		assertFalse(local.trustsMetadataFrom(peer));
	}

	@Test void forksReconcileRoomsAndRespectPolicyChanges() {
		var live=rooms.create(alice,"chat");
		var events=new ArrayList<Blob>();
		try (var watch=live.room().getWatcher().watch((a,b) -> b.visitNewPosts(a,p -> events.add(p.id())))) {
			var draft=rooms.fork();
			var first=draft.get(live.roomID()).room().post(alice,"first");
			var second=live.room().post(alice,"second");
			draft.create(bob,"other");
			draft.sync();
			assertEquals(2,rooms.count());
			assertEquals(java.util.List.of(second,first),events);
			draft.get(live.roomID()).room().post(alice,"pending");
			live.setWriter(alice.getAccountKey(),false);
			assertThrows(MergeConflictException.class,draft::sync);
			assertEquals(2,live.room().count());
		}
	}

	@Test void forkResolvesManagementByTimeAndConversationByPostID() {
		var local=replica(new AtomicLong(10));
		var live=local.create(alice,"Shared");
		var fork=local.fork();
		var draft=fork.get(live.roomID());
		live.setShare(bob.getAccountKey(),true);
		draft.setShare(relay.getAccountKey(),true);
		var first=draft.room().post(alice,"first");
		var second=live.room().post(alice,"second");
		fork.sync();
		assertEquals(12,live.timestamp());
		assertEquals(Set.of(DID.forKey(relay.getAccountKey())),live.shares());
		assertNotNull(live.room().get(first));
		assertNotNull(live.room().get(second));
	}

	@Test void reopeningKeepsContentAndGrants() throws Exception {
		File file;
		Blob id;
		var empty=Index.<Blob,ACell>none();
		try (var store=EtchStore.createTemp("rooms"); var host=LatticeHost.open(empty,store)) {
			file=store.getFile();
			var local=new Rooms(host.cursor()).create(alice,"Stored");
			id=local.roomID();
			local.setSource(relay.getAccountKey(),true);
			local.setMetadataSource(relay.getAccountKey());
			local.setShare(bob.getAccountKey(),true);
			local.room().post(alice,"hello");
			host.checkpoint();
		}
		try (var store=EtchStore.create(file); var host=LatticeHost.open(empty,store)) {
			var local=new Rooms(host.cursor()).get(id);
			assertTrue(local.acceptsFrom(relay.getAccountKey()));
			assertFalse(local.sharesWith(relay.getAccountKey()));
			assertEquals(DID.forKey(relay.getAccountKey()),local.metadataSource());
			assertEquals(Set.of(DID.forKey(bob.getAccountKey())),local.shares());
			assertEquals(Set.of(DID.forKey(relay.getAccountKey())),local.sources());
			assertEquals(Set.of(DID.forKey(alice.getAccountKey())),local.writers());
			local.room().post(alice,"again");
			assertEquals(2,local.room().count());
		}
	}
}
