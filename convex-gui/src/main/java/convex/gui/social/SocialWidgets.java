package convex.gui.social;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;

import javax.swing.DefaultListModel;
import javax.swing.JComponent;
import javax.swing.JOptionPane;

import convex.core.data.ACell;
import convex.core.data.AHashMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Keyword;
import convex.gui.components.Toast;
import convex.gui.identity.Identity;
import convex.gui.identity.IdentityChip;
import convex.gui.identity.IdentityChip.Form;
import convex.gui.identity.Names;
import convex.gui.keys.KeyRing;
import convex.gui.utils.Toolkit;

/** Shared pieces of the social views. */
final class SocialWidgets {
	private static final DateTimeFormatter TIME=DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT);

	private SocialWidgets() {}

	/** A chip showing a person, as {@link #show} does. */
	static IdentityChip chip(Form form,SocialSession session,AString did,AHashMap<Keyword,ACell> row) {
		var chip=new IdentityChip(KeyRing.get(),form);
		show(chip,session,did,row);
		return chip;
	}

	/** Shows a person with the names a row holds for them, and what the user can do as them on the session's node. */
	static void show(IdentityChip chip,SocialSession session,AString did,AHashMap<Keyword,ACell> row) {
		chip.setIdentity(Identity.of(did),Names.of(row.get(SocialSession.LOCAL_NAME),row.get(SocialSession.NAME)),
			session.node().getDIDAuthorizer());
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
