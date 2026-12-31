package convex.gui.node;

import java.util.Set;
import java.util.function.UnaryOperator;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.Keyword;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.gui.utils.UpdateSignal;
import convex.gui.utils.UpdateTrigger;
import convex.p2p.AddressBook;
import convex.p2p.LocalRecord;
import convex.p2p.P2PNode;

/**
 * The user's address book, which Convex Desktop's windows share: their private data about
 * any identity, such as the name they know it by. The desktop's node keeps it as a local
 * record, which it does not publish.
 *
 * <pre>
 * [:local &lt;node key&gt; :address-book]
 * {:timestamp t
 *  :entries   {&lt;DID&gt; {:timestamp t, :data {"name" &lt;local name&gt;}}}}
 * </pre>
 *
 * <p>An identity is saved while it has an entry, which may record nothing about it.</p>
 *
 * <p>There is always a book for a view to hold, but it is closed while the node is not
 * running: it then has no entries and refuses edits. Safe to use from any thread.</p>
 */
public final class UserAddressBook {
	static final Keyword KEY=Keyword.intern("address-book");
	static final Keyword ENTRIES=Keyword.intern("entries");
	/** The local name in an entry's data */
	static final AString NAME=Strings.intern("name");

	private record Open(AddressBook book,Runnable save) {}

	private final UpdateSignal changes=new UpdateSignal();
	private volatile Open open;

	/** Opens the book a node keeps, once. */
	void open(P2PNode node) {
		LocalRecord record=node.getApplication().addLocal(KEY);
		open(AddressBook.bind(record.field(ENTRIES,null)),() -> {
			record.sync();
			node.getNodeServer().getHost().sync();
		});
	}

	/** Opens a book, with the action that keeps an edit to it. */
	void open(AddressBook book,Runnable save) {
		book.watch((before,after) -> changes.fire());
		open=new Open(book,save);
		changes.fire();
	}

	/** Whether the book can be edited, which it can while the node that keeps it runs. */
	public boolean isOpen() { return open!=null; }

	/** The identities the user has saved. */
	public Set<AString> identities() {
		Open current=open;
		return current==null?Set.of():current.book().entries().keySet();
	}

	/** The user's own name for exactly this identity, or null if they have given it none. */
	public AString name(AString did) {
		Open current=open;
		AHashMap<ACell,ACell> data=current==null?null:current.book().get(did);
		return data!=null && data.get(NAME) instanceof AString name?name:null;
	}

	/** Whether the user has saved this identity. */
	public boolean isSaved(AString did) {
		Open current=open;
		return current!=null && current.book().get(did)!=null;
	}

	/**
	 * Saves an identity, keeping anything already recorded about it.
	 *
	 * @param did canonical base DID
	 * @throws IllegalStateException if the book is not open
	 */
	public void save(AString did) {
		edit(did,data -> data==null?Maps.empty():data);
	}

	/**
	 * Removes a saved identity, with everything recorded about it.
	 *
	 * @param did canonical base DID
	 * @throws IllegalStateException if the book is not open
	 */
	public void remove(AString did) {
		edit(did,data -> null);
	}

	/**
	 * Names an identity, which saves it. A blank name clears the name, and the identity
	 * stays saved if it was.
	 *
	 * @param did canonical base DID
	 * @param name local name
	 * @throws IllegalStateException if the book is not open
	 */
	public void setName(AString did,String name) {
		edit(did,data -> {
			if (name.isBlank()) return data==null?null:data.dissoc(NAME);
			if (data==null) data=Maps.empty();
			return data.assoc(NAME,Strings.create(name.strip()));
		});
	}

	/** Edits the data of one entry, null being no entry, and keeps the change. */
	private void edit(AString did,UnaryOperator<AHashMap<ACell,ACell>> change) {
		Open current=open;
		if (current==null) throw new IllegalStateException("The address book needs the desktop's P2P node, which is not running");
		current.book().update(did,change);
		current.save().run();
	}

	/** Signals when an entry may have changed, or the book has opened. */
	public UpdateTrigger changes() { return changes; }
}
