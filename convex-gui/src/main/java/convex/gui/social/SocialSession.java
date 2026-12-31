package convex.gui.social;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.auth.did.DID;
import convex.core.crypto.AKeyPair;
import convex.core.cvm.Keywords;
import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Blob;
import convex.core.data.Index;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.ConfigUtils;
import convex.core.util.FileUtils;
import convex.core.util.JSON;
import convex.gui.models.StateModel;
import convex.gui.utils.UpdateTrigger;
import convex.net.PeerName;
import convex.net.PeerResolver;
import convex.node.NodeConfig;
import convex.p2p.P2PNode;
import convex.p2p.P2PService;
import convex.social.Room;
import convex.social.SocialEvent;
import convex.social.SocialHelpers;
import convex.social.SocialPost;
import convex.social.SocialUser;
import convex.social.TimelineEntry;
import convex.social.TimelinePosition;

/**
 * One person's use of a P2P node: what they see of its public rooms and social users,
 * and what they do there. All of it is lattice state held by the node; the session adds
 * only the key they signed in with.
 *
 * <p>Views are immutable rows for {@link convex.gui.components.LatticePanel}s, read again
 * whenever {@link #changes()} signals. Views and actions can block, so call them off the
 * EDT. An action shares its result with connected peers before it returns.</p>
 */
public final class SocialSession implements AutoCloseable {
	private static final Logger log=LoggerFactory.getLogger(SocialSession.class);

	/** Default folder of the node's settings and store */
	static final String DEFAULT_FOLDER="~/.convex/social";
	static final String SETTINGS_FILE="node.json5";
	static final String STORE_FILE="social.etch";

	/** Most posts a view shows */
	static final int MAX_POSTS=200;

	/** Row fields: a room or post ID, or a person's DID */
	static final Keyword ID=Keywords.ID;
	/** The name of a room or person, or nil if this node has none */
	static final Keyword NAME=Keywords.NAME;
	static final Keyword AUTHOR=SocialEvent.AUTHOR;
	static final Keyword TEXT=SocialPost.TEXT;
	static final Keyword TIMESTAMP=SocialPost.TIMESTAMP;
	/** The row of the post replied to, if this node holds it */
	static final Keyword PARENT=Keyword.intern("parent");
	static final Keyword COUNT=Keyword.intern("count");
	static final Keyword FOLLOWING=Keyword.intern("following");

	private final P2PService service;
	private final StateModel<AString> user=new StateModel<>();
	private volatile AKeyPair key;

	SocialSession(P2PService service) {
		this.service=service;
	}

	/**
	 * Opens the node kept in a folder, creating it with a new key on first use. Its
	 * {@code node.json5} holds the settings {@code convex p2p start} reads; the node makes
	 * outbound connections only, unless they set a port.
	 *
	 * @param folder folder holding the node's settings and store
	 * @throws IOException if the folder is in use or cannot be read
	 */
	static SocialSession open(File folder) throws IOException, InterruptedException {
		File settings=new File(folder,SETTINGS_FILE);
		if (!settings.exists()) createSettings(settings);
		AMap<AString,ACell> defaults=Maps.of(NodeConfig.PORT,CVMLong.create(-1),
			P2PNode.STORE,new File(folder,STORE_FILE).getPath());
		return new SocialSession(P2PService.open(defaults.merge(ConfigUtils.readConfigFile(settings.getPath()))));
	}

	private static void createSettings(File file) throws IOException {
		FileUtils.ensureFilePath(file);
		Files.createFile(file.toPath());
		// Before the key is written: only its owner should read it
		file.setReadable(false,false);
		file.setReadable(true,true);
		AMap<AString,ACell> settings=Maps.of(P2PNode.KEYPAIR,AKeyPair.generate().getSeed().toHexString());
		Files.writeString(file.toPath(),JSON.toStringPretty(settings)+"\n");
	}

	P2PNode node() { return service.node(); }

	/** Signals when a view of the network, or who is signed in, may have changed. */
	UpdateTrigger changes() {
		var network=UpdateTrigger.changes(node().getApplication());
		var identity=UpdateTrigger.changes(user);
		return refresh -> {
			Runnable first=network.subscribe(refresh), second=identity.subscribe(refresh);
			return () -> {
				first.run();
				second.run();
			};
		};
	}

	@Override public void close() { service.close(); }

	// ===== Views =====

	/** The signed-in person, or nil. */
	AHashMap<Keyword,ACell> me() {
		AString did=user.getValue();
		return did==null?null:person(did);
	}

	/** Joined rooms, oldest first. */
	AVector<AHashMap<Keyword,ACell>> rooms() {
		return rows(node().joinedRooms(),id -> {
			Room room=node().rooms().room(id);
			return Maps.of(ID,id,NAME,room==null?null:room.name(),COUNT,CVMLong.create(room==null?0:room.count()));
		});
	}

	/** The latest posts in a room, oldest first. */
	AVector<AHashMap<Keyword,ACell>> posts(Blob id) {
		Room room=node().rooms().room(id);
		if (room==null) return Vectors.empty();
		return rows(room.history(null,MAX_POSTS).reversed(),post -> {
			Room.Post parent=post.replyTo()==null?null:room.get(post.replyTo());
			return post(post.id(),post.actor(),post.timestamp(),post.text())
				.assoc(PARENT,parent==null?null:post(parent.id(),parent.actor(),parent.timestamp(),parent.text()));
		});
	}

	/** The latest posts by the signed-in person and those they follow, oldest first. */
	AVector<AHashMap<Keyword,ACell>> timeline() {
		AString me=user.getValue();
		if (me==null) return Vectors.empty();
		Set<AString> authors=new HashSet<>(following(me));
		authors.add(me);
		authors.removeIf(did -> !hasPublicState(did));
		Map<AString,Index<Blob,ACell>> feeds=new HashMap<>();
		List<TimelineEntry> entries=new ArrayList<>();
		for (AString author:authors) {
			var feed=node().social().user(author).feed();
			if (!feed.exists()) continue;
			feeds.put(author,feed.value());
			try {
				entries.addAll(SocialHelpers.buildTimeline(Map.of(author,feed.value()),(TimelinePosition)null,MAX_POSTS));
			} catch (RuntimeException e) {
				// A feed is its owner's alone, so a malformed one hides only itself
				log.debug("Ignoring malformed feed of {}",author,e);
			}
		}
		entries.sort(Comparator.naturalOrder());
		return rows(entries.subList(Math.max(0,entries.size()-MAX_POSTS),entries.size()),entry -> {
			var parentFeed=feeds.get(RT.ensureString(entry.post().get(SocialPost.REPLY_DID)));
			AHashMap<Keyword,ACell> parent=null;
			if (parentFeed!=null && entry.post().get(SocialPost.REPLY_TO) instanceof Blob id && id.count()>=8) {
				AHashMap<Keyword,ACell> post=RT.ensureHashMap(parentFeed.get(id));
				if (post!=null && !SocialPost.isDeleted(post)) {
					parent=post(id,(AString)entry.post().get(SocialPost.REPLY_DID),SocialPost.extractTimestamp(id),post.get(TEXT));
				}
			}
			return post(entry.postKey(),entry.author(),entry.timestamp(),entry.post().get(TEXT)).assoc(PARENT,parent);
		});
	}

	/** Everyone whose public state this node holds or the signed-in person follows, those followed first. */
	AVector<AHashMap<Keyword,ACell>> people() {
		AString me=user.getValue();
		Set<AString> followed=me==null?Set.of():following(me);
		Set<AString> known=new HashSet<>(followed);
		var social=node().social();
		if (social.exists()) social.value().forEach((did,slot) -> { if (did instanceof AString s) known.add(s); });
		known.remove(me);
		List<AString> sorted=new ArrayList<>(known);
		sorted.sort(Comparator.comparing((AString did) -> !followed.contains(did)).thenComparing(Comparator.naturalOrder()));
		return rows(sorted,did -> person(did).assoc(FOLLOWING,CVMBool.create(followed.contains(did))));
	}

	private Set<AString> following(AString did) {
		Set<AString> active=node().social().user(did).follows().getActive();
		return active==null?Set.of():active;
	}

	private AHashMap<Keyword,ACell> person(AString did) {
		return Maps.of(ID,did,NAME,hasPublicState(did)?node().social().user(did).profile().name():null);
	}

	/** Whether someone can have a profile and feed. An identity hosted by another key can only post in rooms. */
	private static boolean hasPublicState(AString did) {
		return !did.startsWith("did:key:") || DID.keyFromDID(did)!=null;
	}

	private AHashMap<Keyword,ACell> post(Blob id,AString author,long timestamp,ACell content) {
		// Feeds do not limit their posts, so show no more than a room would accept
		AString text=RT.ensureString(content);
		if (text!=null && text.count()>SocialEvent.MAX_TEXT_BYTES) text=text.slice(0,SocialEvent.MAX_TEXT_BYTES);
		return Maps.of(ID,id,AUTHOR,author,NAME,person(author).get(NAME),TIMESTAMP,CVMLong.create(timestamp),
			TEXT,text==null?Strings.EMPTY:text);
	}

	private static <T> AVector<AHashMap<Keyword,ACell>> rows(List<T> items,Function<T,AHashMap<Keyword,ACell>> row) {
		AVector<AHashMap<Keyword,ACell>> rows=Vectors.empty();
		for (T item:items) rows=rows.conj(row.apply(item));
		return rows;
	}

	// ===== Actions =====

	/** Uses a key as the person acting in this session, or none if null. */
	void signIn(AKeyPair key) {
		if (key!=null) node().social(key);
		this.key=key;
		user.setValue(key==null?null:DID.forKey(key.getAccountKey()));
	}

	private AKeyPair signedIn() {
		AKeyPair current=key;
		if (current==null) throw new IllegalStateException("Sign in first");
		return current;
	}

	private SocialUser self() {
		return node().social().user(signedIn().getAccountKey());
	}

	private void share() { node().getNodeServer().getHost().sync(); }

	void setName(String name) {
		self().profile().setName(name);
		share();
	}

	/** Creates and joins a room, returning its ID. */
	Blob createRoom(String name) {
		Blob id=node().createRoom(signedIn(),name).roomID();
		share();
		return id;
	}

	void joinRoom(Blob id) {
		node().joinRoom(id);
		share();
	}

	void leaveRoom(Blob id) {
		node().leaveRoom(id);
		share();
	}

	/** Posts in a room, in reply to the post of a row unless that is null. */
	void postInRoom(Blob id,String text,AHashMap<Keyword,ACell> parent) {
		Room room=node().rooms().room(id);
		if (room==null) throw new IllegalStateException("This room has not arrived yet");
		AKeyPair author=signedIn();
		room.post(DID.forKey(author.getAccountKey()),author::signData,text,parent==null?null:(Blob)parent.get(ID));
		share();
	}

	/** Posts to the signed-in person's own feed, in reply to the post of a row unless that is null. */
	void postToFeed(String text,AHashMap<Keyword,ACell> parent) {
		var feed=self().feed();
		if (parent==null) feed.post(text);
		else feed.reply(text,(Blob)parent.get(ID),(AString)parent.get(AUTHOR));
		share();
	}

	void follow(AString did,boolean following) {
		var follows=self().follows();
		if (following && !hasPublicState(did)) {
			throw new IllegalArgumentException("A hosted identity has no posts to follow: "+did);
		}
		if (following) follows.follow(did);
		else follows.unfollow(did);
		share();
	}

	/**
	 * Connects to a node and remembers it as a seed, so that the next start can use it.
	 *
	 * @param address peer name, as {@link PeerResolver#parse} reads it
	 */
	CompletableFuture<Void> connect(String address) {
		PeerName name=PeerResolver.parse(address.trim());
		return node().connect(name).thenAccept(peer -> {
			node().addSeed(name);
			share();
		});
	}
}
