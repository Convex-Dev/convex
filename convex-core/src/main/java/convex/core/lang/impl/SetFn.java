package convex.core.lang.impl;

import java.util.function.Consumer;

import convex.core.cvm.Context;
import convex.core.data.ACell;
import convex.core.data.ASet;
import convex.core.data.prim.CVMBool;
import convex.core.data.util.BlobBuilder;

public class SetFn<T extends ACell> extends ADataFn<CVMBool> {

	private ASet<T> set;

	SetFn(ASet<T> m) {
		this.set = m;
	}

	public static <T extends ACell> SetFn<T> wrap(ASet<T> m) {
		return new SetFn<T>(m);
	}

	@Override
	@SuppressWarnings("unchecked")
	public Iterable<CVMBool> getMatches(ACell key) {
		return set.getMatches((T)key);
	}

	@Override
	@SuppressWarnings("unchecked")
	public void forEachMatch(ACell key, Consumer<? super CVMBool> visitor) {
		set.forEachMatch((T)key,visitor);
	}

	@Override
	public Context invoke(Context context, ACell[] args) {
		return switch (args.length) {
			case 1 -> context.withResult(set.get(args[0]));
			case 2 -> context.withResult(set.get(args[0],args[1]));
			default -> context.withArityError("Expected arity 1 or 2 for set lookup but got: " + args.length);
		};
	}

	@Override
	public boolean print(BlobBuilder sb,long limit) {
		return set.print(sb,limit);
	}

	@Override
	public ACell toCanonical() {
		return set.getCanonical();
	}

}
