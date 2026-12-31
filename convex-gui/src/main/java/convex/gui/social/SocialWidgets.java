package convex.gui.social;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;

import javax.swing.DefaultListModel;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JOptionPane;

import convex.auth.did.DID;
import convex.auth.did.DIDKey;
import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.AccountKey;
import convex.core.data.Hash;
import convex.gui.components.Identicon;
import convex.gui.components.Toast;
import convex.gui.utils.Toolkit;

/** Shared pieces of the social views. Names and DIDs come from other people, so none is taken as proof of the other. */
final class SocialWidgets {
	private static final DateTimeFormatter TIME=DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT);
	private static final int ROOT_DID_LENGTH=(int)DID.forKey(AccountKey.ZERO).count();
	private static final int KEY_CHARS=8;

	private SocialWidgets() {}

	/** A name with characters that could disguise it removed, or the fallback if nothing is left. */
	static String name(ACell name,String fallback) {
		if (name==null) return fallback;
		String clean=name.toString().replaceAll("\\p{C}+"," ").strip();
		return clean.isEmpty()?fallback:clean;
	}

	/** The end of a DID, enough to tell apart people who use the same name. */
	static String shortDID(AString did) {
		String text=did.toString();
		return DIDKey.controllerKey(did)==null?text:"…"+text.substring(ROOT_DID_LENGTH-KEY_CHARS);
	}

	/** A person's name, if they have one, always with the end of their DID. */
	static String person(ACell name,AString did) {
		String shown=name(name,null);
		return shown==null?shortDID(did):shown+"  "+shortDID(did);
	}

	/** Shows the person whose DID is given, with the whole DID as a tooltip. */
	static JLabel personLabel(ACell name,AString did) {
		JLabel label=new JLabel(person(name,did));
		label.setToolTipText(did.toString());
		return label;
	}

	/** An icon unique to a DID, including one of several identities hosted by one key. */
	static Identicon identicon(AString did) {
		AccountKey key=DID.keyFromDID(did);
		return new Identicon(key!=null?key:Hash.get(did),Toolkit.IDENTICON_SIZE_LARGE);
	}

	static String time(long timestamp) {
		return TIME.format(Instant.ofEpochMilli(timestamp).atZone(ZoneId.systemDefault()));
	}

	static void copy(JComponent near,String what,String text) {
		Toolkit.copyToClipboard(text);
		Toast.display(near,what+" copied",Toast.INFO);
	}

	/** Asks for a line of text, returning null if cancelled or blank. */
	static String ask(JComponent near,String title,String message) {
		String text=JOptionPane.showInputDialog(near,message,title,JOptionPane.QUESTION_MESSAGE);
		return text==null || text.isBlank()?null:text.strip();
	}

	/**
	 * Brings a list model up to date with rows, touching only the rows that differ when
	 * posts were added at the end and older ones dropped from the start.
	 */
	static <E extends ACell> void update(DefaultListModel<E> model,AVector<E> rows) {
		while (!model.isEmpty() && (rows.isEmpty() || !model.get(0).equals(rows.get(0)))) model.remove(0);
		int same=0;
		while (same<model.size() && same<rows.count() && model.get(same).equals(rows.get(same))) same++;
		if (same<model.size()) model.removeRange(same,model.size()-1);
		for (long i=same;i<rows.count();i++) model.addElement(rows.get(i));
	}
}
