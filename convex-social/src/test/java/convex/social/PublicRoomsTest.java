package convex.social;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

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
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMLong;
import convex.lattice.cursor.Root;

class PublicRoomsTest {
	private final AKeyPair alice=AKeyPair.createSeeded(951);
	private final AKeyPair bob=AKeyPair.createSeeded(952);
	private final AtomicLong time=new AtomicLong(10);

	private PublicRooms replica() {
		return new PublicRooms(new Root<>(),DIDKeyAuthorizer.CONVEX,() -> CVMLong.create(time.getAndIncrement()));
	}

	@Test void anyoneCanJoinWithTheIDAloneAndPost() {
		var here=replica();
		var there=replica();
		var room=here.create(alice,"Gardening");
		var question=room.post(alice,"Which roses?");
		there.merge(here.value());
		var copy=there.room(room.roomID());
		assertEquals(Strings.create("Gardening"),copy.name());
		assertEquals(DID.forKey(alice.getAccountKey()),copy.creatorDID());
		var answer=copy.post(DID.forKey(bob.getAccountKey()),bob::signData,"Climbing ones",question);
		time.set(100);
		var meanwhile=room.post(alice,"Anyone?");
		var before=here.value();
		here.merge(there.value());
		there.merge(before);
		assertEquals(here.value(),there.value());
		assertEquals(List.of(meanwhile,answer,question),room.history(null,10).stream().map(Room.Post::id).toList());
		assertEquals(question,room.get(answer).replyTo());
	}

	@Test void aRoomNamesTheIdentityThatOpenedItNotTheKeyThatSigned() {
		var here=replica();
		var agent=DID.forKey(alice.getAccountKey()).append(":g:scout");
		var room=here.create(agent,alice,"Pruning");
		assertEquals(agent,room.creatorDID());
		var there=replica();
		there.merge(here.value());
		assertEquals(agent,there.room(room.roomID()).creatorDID());
		var before=here.value();
		assertThrows(IllegalArgumentException.class,() -> here.create(agent,bob,"Pruning"));
		assertThrows(NullPointerException.class,() -> here.create(null,alice,"Pruning"));
		assertEquals(before,here.value());
	}

	@Test void aRoomIsAcceptedOnlyUnderTheIDItsOpeningEventProves() {
		var source=replica();
		var first=source.create(alice,"One");
		var second=source.create(alice,"Two");
		var records=source.value();
		var target=replica();
		target.merge(Index.of(first.roomID(),records.get(second.roomID())));
		assertEquals(Index.none(),target.value());
		target.merge(Index.of(first.roomID(),records.get(first.roomID())));
		target.merge(Index.of(first.roomID(),records.get(second.roomID())));
		assertEquals(records.get(first.roomID()),target.value().get(first.roomID()));
		assertNull(target.room(second.roomID()));
	}

	@Test void malformedAndForgedDeliveriesChangeNothing() {
		var source=replica();
		var room=source.create(alice,"One");
		var id=room.roomID();
		var record=source.value().get(id);
		var opening=(AHashMap<?,?>)room.genesis().getValue();
		var target=replica();
		ACell[] records= {null,CVMLong.ONE,Maps.empty(),record.dissoc(Keywords.GENESIS),
			record.assoc(Keywords.GENESIS,CVMLong.ONE),record.assoc(Keywords.GENESIS,alice.signData(CVMLong.ONE)),
			record.assoc(Keywords.GENESIS,bob.signData(opening)),record.assoc(RoomLattice.EVENTS,CVMLong.ONE)};
		for (ACell bad:records) target.merge(Index.of(id,bad));
		target.merge(Index.of(Strings.create("room"),record));
		target.merge(Vectors.of(record));
		target.merge(null);
		assertEquals(Index.none(),target.value());

		target.merge(source.value());
		var held=target.value();
		for (ACell bad:records) target.merge(Index.of(id,bad));
		// Bob signs a post that claims to be Alice's
		var claimed=alice.signData(SocialEvent.post(DID.forKey(alice.getAccountKey()),5,"mine")
			.assoc(RoomLattice.ROOM,id).assoc(RoomLattice.NONCE,RoomLattice.nonce()));
		var forged=bob.signData(claimed.getValue());
		target.merge(Index.of(id,record.assoc(RoomLattice.EVENTS,
			Index.of(SignedSocialEvent.indexKey(forged),forged))));
		assertEquals(held,target.value());
		assertEquals(0,target.room(id).count());
	}

	/** A delivery names the whole room, so it can be judged by its own opening event. */
	@Test void deliveriesAtARoomPathMergeAndPartsOfARoomDoNot() {
		var source=replica();
		var room=source.create(alice,"One");
		room.post(alice,"hello");
		var id=room.roomID();
		var target=replica();
		target.mergeAt(room.events(),id,RoomLattice.EVENTS);
		assertNull(target.value());
		target.mergeAt(room.value(),id);
		assertEquals(source.value(),target.value());
	}

	@Test void droppingARoomIsLocalAndSurvivesAForkSync() {
		var rooms=replica();
		var kept=rooms.create(alice,"Kept").roomID();
		var gone=rooms.create(alice,"Gone").roomID();
		assertFalse(rooms.drop(Blob.EMPTY));
		var draft=rooms.fork();
		draft.room(kept).post(alice,"draft");
		assertTrue(draft.drop(gone));
		assertFalse(draft.drop(gone));
		rooms.room(kept).post(bob,"live");
		draft.sync();
		assertNull(rooms.room(gone));
		assertEquals(2,rooms.room(kept).count());
	}

	@Test void watchesReportNewRoomsAndPosts() {
		var rooms=replica();
		var counts=new ArrayList<Long>();
		try (var watch=rooms.getWatcher().watch((before,after) -> counts.add(after.value().count()))) {
			var room=rooms.create(alice,"One");
			room.post(alice,"hello");
			rooms.create(bob,"Two");
		}
		assertEquals(List.of(1L,1L,2L),counts);
	}

	@Test void composesUnderTheApplicationRegion() {
		var source=replica();
		var room=source.create(alice,"One");
		var root=convex.lattice.generic.KeyedLattice.create(PublicRooms.KEY,PublicRooms.LATTICE);
		Index<Keyword,ACell> merged=root.merge(root.zero(),Index.of(PublicRooms.KEY,source.value()));
		assertEquals(source.value(),merged.get(PublicRooms.KEY));
		assertNotNull(root.path(PublicRooms.KEY,room.roomID()));
	}
}
