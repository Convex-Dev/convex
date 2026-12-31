package convex.gui.components;

import javax.swing.DefaultListModel;
import javax.swing.JComponent;
import javax.swing.JOptionPane;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.gui.utils.Toolkit;

/** Small pieces that views share. Use on the EDT. */
public final class Widgets {
	private Widgets() {}

	/** Copies text to the clipboard and says so. */
	public static void copy(JComponent near,String what,String text) {
		Toolkit.copyToClipboard(text);
		Toast.display(near,what+" copied",Toast.INFO);
	}

	/** Asks for a line of text, returning null if cancelled or blank. */
	public static String ask(JComponent near,String title,String message) {
		String text=JOptionPane.showInputDialog(near,message,title,JOptionPane.QUESTION_MESSAGE);
		return text==null || text.isBlank()?null:text.strip();
	}

	/**
	 * Brings a list model up to date with rows, touching only the rows that differ when
	 * rows were added at the end and older ones dropped from the start.
	 */
	public static <E extends ACell> void update(DefaultListModel<E> model,AVector<E> rows) {
		while (!model.isEmpty() && (rows.isEmpty() || !model.get(0).equals(rows.get(0)))) model.remove(0);
		int same=0;
		while (same<model.size() && same<rows.count() && model.get(same).equals(rows.get(same))) same++;
		if (same<model.size()) model.removeRange(same,model.size()-1);
		for (long i=same;i<rows.count();i++) model.addElement(rows.get(i));
	}
}
